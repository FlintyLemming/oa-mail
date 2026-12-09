package moe.flinty.oamail.attachment

import java.util.Locale

enum class AttachmentState {
    NOT_DOWNLOADED,
    DOWNLOADING,
    READY,
    FAILED,
}

const val DEFAULT_ATTACHMENT_FILENAME = "attachment"
const val DEFAULT_ATTACHMENT_MIME_TYPE = "application/octet-stream"
const val MAX_SAFE_DISPLAY_FILENAME_LENGTH = 180

private val MIME_TOKEN_REGEX = Regex("^[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+$")

/**
 * Produces a safe display/export suggestion name for an attachment.
 *
 * Security boundaries:
 * - Strips Unix and Windows path prefixes and traversal segments (`../`, `C:\...`, `.`, `..`).
 * - Strips ASCII C0/DEL, C1 control characters, and Unicode format/BiDi override controls
 *   (e.g., U+202E RLO, LRI/RLI/FSI/PDI) to prevent visual extension spoofing — note that this is
 *   name normalization only and NOT content-level malware/security scanning.
 * - Never use the returned string as a private cache filename; private objects always use random
 *   [moe.flinty.oamail.cache.ObjectId] names.
 */
fun safeDisplayFilename(raw: String): String {
    val basename = raw.replace('\\', '/').substringAfterLast('/')
    val filtered = buildString(minOf(basename.length, MAX_SAFE_DISPLAY_FILENAME_LENGTH)) {
        for (ch in basename) {
            if (isForbiddenFilenameChar(ch)) continue
            append(ch)
        }
    }.trim()

    val bounded = truncateSafely(filtered, MAX_SAFE_DISPLAY_FILENAME_LENGTH).trim()
    if (bounded.isEmpty() || bounded == "." || bounded == "..") {
        return DEFAULT_ATTACHMENT_FILENAME
    }
    return bounded
}

/**
 * Normalizes a declared attachment MIME type to canonical lowercase `type/subtype` without
 * parameters, falling back to [DEFAULT_ATTACHMENT_MIME_TYPE] (`application/octet-stream`) when
 * missing, blank, or malformed.
 */
fun normalizedAttachmentMimeType(raw: String?): String {
    if (raw.isNullOrBlank()) return DEFAULT_ATTACHMENT_MIME_TYPE
    val base = raw.substringBefore(';').trim().lowercase(Locale.ROOT)
    if (base.isEmpty() || base.length > 128) return DEFAULT_ATTACHMENT_MIME_TYPE
    return if (MIME_TOKEN_REGEX.matches(base)) base else DEFAULT_ATTACHMENT_MIME_TYPE
}

private fun isForbiddenFilenameChar(ch: Char): Boolean {
    val code = ch.code
    if (code < 0x20 || code == 0x7F || code in 0x80..0x9F) return true
    // Strip Unicode BiDi overrides, isolates, direction marks, zero-width & format characters.
    if (Character.getType(ch) == Character.FORMAT.toInt()) return true
    return when (code) {
        0x061C, // Arabic Letter Mark
        0x200E, // LRM
        0x200F, // RLM
        in 0x202A..0x202E, // LRE, RLE, PDF, LRO, RLO
        in 0x2066..0x2069, // LRI, RLI, FSI, PDI
        0xFEFF, // BOM / ZWNBSP
        -> true
        else -> false
    }
}

private fun truncateSafely(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    var end = maxChars
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) {
        end--
    }
    return text.substring(0, end)
}
