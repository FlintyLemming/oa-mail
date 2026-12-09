package moe.flinty.oamail.attachment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentNamesTest {
    @Test
    fun filenameNeverBecomesPrivateStoragePath() {
        assertEquals("report.pdf", safeDisplayFilename("../../report.pdf"))
        assertEquals("report.pdf", safeDisplayFilename("C:\\temp\\report.pdf"))
        assertEquals("attachment", safeDisplayFilename("\u0000"))
    }

    @Test
    fun stripsTraversalDotSegmentsControlsBidiOverridesAndBoundsLength() {
        assertEquals("attachment", safeDisplayFilename("."))
        assertEquals("attachment", safeDisplayFilename(".."))
        assertEquals("attachment", safeDisplayFilename("../../../"))
        assertEquals("attachment", safeDisplayFilename("folder/.."))
        assertEquals("passwd", safeDisplayFilename("/etc/passwd"))
        assertEquals("file.txt", safeDisplayFilename("dir\\sub\\file.txt"))

        // Unicode BiDi override (RLO U+202E) and isolates must be stripped to prevent visual spoofing.
        val spoofed = safeDisplayFilename("invoice\u202Efdp.exe")
        assertEquals("invoicefdp.exe", spoofed)
        assertFalse(spoofed.contains('\u202E'))

        val isolates = safeDisplayFilename("a\u2066b\u2069c\u200Ed\u200Fe\u061Cf\uFEFF.pdf")
        assertEquals("abcdef.pdf", isolates)

        // Control chars (ASCII C0, DEL, C1) removed.
        assertEquals("badname.txt", safeDisplayFilename("bad\r\n\t\u007f\u0085name.txt"))
        assertEquals("attachment", safeDisplayFilename("   \t\r\n  "))
        assertEquals("attachment", safeDisplayFilename(""))

        // Length bounded to 180 chars without splitting surrogate pairs.
        val longAscii = "a".repeat(250) + ".pdf"
        val truncated = safeDisplayFilename(longAscii)
        assertEquals(180, truncated.length)
        assertEquals("a".repeat(180), truncated)

        // Emoji (surrogate pair) sitting across boundary index 179..180 must not leave a dangling high surrogate.
        val boundaryEmoji = "x".repeat(179) + "\uD83D\uDCC4.pdf"
        val safeEmoji = safeDisplayFilename(boundaryEmoji)
        assertTrue(safeEmoji.length <= 180)
        assertFalse(Character.isHighSurrogate(safeEmoji.last()))
        assertEquals("x".repeat(179), safeEmoji)
    }

    @Test
    fun normalizesAttachmentMimeTypeAndFallsBackToOctetStream() {
        assertEquals("application/octet-stream", normalizedAttachmentMimeType(null))
        assertEquals("application/octet-stream", normalizedAttachmentMimeType(""))
        assertEquals("application/octet-stream", normalizedAttachmentMimeType("   "))
        assertEquals("application/octet-stream", normalizedAttachmentMimeType("not-a-valid-mime"))
        assertEquals("application/octet-stream", normalizedAttachmentMimeType("application/"))
        assertEquals("application/octet-stream", normalizedAttachmentMimeType("/pdf"))
        assertEquals("application/pdf", normalizedAttachmentMimeType("APPLICATION/PDF; name=\"report.pdf\""))
        assertEquals("image/png", normalizedAttachmentMimeType("image/png"))
        assertEquals("text/plain", normalizedAttachmentMimeType("text/plain; charset=utf-8"))
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            normalizedAttachmentMimeType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        )
    }

    @Test
    fun attachmentStateCoversRequiredLifecycleStates() {
        assertEquals(
            setOf(
                AttachmentState.NOT_DOWNLOADED,
                AttachmentState.DOWNLOADING,
                AttachmentState.READY,
                AttachmentState.FAILED,
            ),
            AttachmentState.entries.toSet(),
        )
    }
}
