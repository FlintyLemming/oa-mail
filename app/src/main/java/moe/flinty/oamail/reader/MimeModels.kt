package moe.flinty.oamail.reader

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Locale
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.mail.RemoteAttachment

data class Mailbox(
    val address: String,
    val displayName: String?,
)

data class MailHeaders(
    val from: List<Mailbox>,
    val to: List<Mailbox>,
    val cc: List<Mailbox>,
    val bcc: List<Mailbox>,
    val subject: String?,
    val sentAt: Instant?,
)

sealed interface AttachmentRef {
    data class Remote(val reference: RemoteAttachment) : AttachmentRef

    data class Embedded(
        val partId: String,
        val objectId: ObjectId,
        val filename: String,
        val mimeType: String?,
        val sizeBytes: Long,
    ) : AttachmentRef

    data class Alternatives(
        val label: String,
        val entries: List<AttachmentRef>,
    ) : AttachmentRef {
        init {
            require(entries.isNotEmpty()) { "Alternatives must contain at least one entry" }
            require(entries.all { it is Remote || it is Embedded }) {
                "Alternatives entries must contain only Remote or Embedded (non-recursive)"
            }
        }
    }
}

data class ParsedBody(
    val headers: MailHeaders,
    val html: ObjectId?,
    val text: ObjectId?,
    val plainSearchText: String,
    val cid: Map<String, ObjectId>,
    val attachments: List<AttachmentRef>,
    val cidMimeTypes: Map<String, String> = emptyMap(),
    val stagedObjectIds: Set<ObjectId> = emptySet(),
)

/**
 * Normalizes a raw MIME `Content-ID` header or CID reference by stripping optional `cid:` prefix
 * and surrounding `< >` delimiters. Rejects URLs, path separators, control characters, and blanks.
 */
fun normalizeContentId(raw: String?): String? {
    if (raw == null) return null
    var value = raw.trim()
    if (value.isEmpty()) return null
    if (value.length >= 4 && value.substring(0, 4).equals("cid:", ignoreCase = true)) {
        value = value.substring(4).trim()
    }
    if (value.startsWith('<') && value.endsWith('>') && value.length >= 2) {
        value = value.substring(1, value.length - 1).trim()
    }
    if (value.isEmpty() || value.length > MAX_CONTENT_ID_LENGTH) return null
    if (value.contains("..")) return null
    for (ch in value) {
        if (ch.code <= 0x20 || ch.code == 0x7F || ch in FORBIDDEN_CID_CHARS) {
            return null
        }
    }
    return value
}

/**
 * Parses an HTML `cid:` URI (RFC 2392, supporting percent-decoding) into a canonical CID key
 * matching [normalizeContentId]. Returns `null` if the URI is not a valid `cid:` reference.
 */
fun normalizeCidUri(rawUri: String?): String? {
    if (rawUri == null) return null
    val trimmed = rawUri.trim()
    if (trimmed.length < 5 || !trimmed.substring(0, 4).equals("cid:", ignoreCase = true)) {
        return null
    }
    val rawRemainder = trimmed.substring(4)
    val decoded = percentDecodeStrict(rawRemainder) ?: return null
    return normalizeContentId(decoded)
}

internal fun normalizeCandidateFilename(raw: String): String {
    val basename = raw.replace('\\', '/').substringAfterLast('/')
    val cleaned = buildString(basename.length) {
        for (ch in basename) {
            if (ch.code >= 0x20 && ch.code != 0x7F && !isBidiOrFormatControl(ch)) {
                append(ch)
            }
        }
    }.trim()
    return cleaned.lowercase(Locale.ROOT)
}

internal fun normalizeCandidateMimeType(raw: String?): String? {
    if (raw == null) return null
    val base = raw.substringBefore(';').trim().lowercase(Locale.ROOT)
    return base.takeIf { it.isNotEmpty() }
}

private fun percentDecodeStrict(input: String): String? {
    if ('%' !in input) return input
    val out = ByteArray(input.length)
    var outIdx = 0
    var i = 0
    while (i < input.length) {
        val ch = input[i]
        if (ch == '%') {
            if (i + 2 >= input.length) return null
            val hi = hexDigit(input[i + 1])
            val lo = hexDigit(input[i + 2])
            if (hi < 0 || lo < 0) return null
            out[outIdx++] = ((hi shl 4) or lo).toByte()
            i += 3
        } else {
            if (ch.code > 0x7F) return null
            out[outIdx++] = ch.code.toByte()
            i++
        }
    }
    return String(out, 0, outIdx, StandardCharsets.UTF_8)
}

private fun hexDigit(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private fun isBidiOrFormatControl(ch: Char): Boolean =
    Character.getType(ch) == Character.FORMAT.toInt()

private const val MAX_CONTENT_ID_LENGTH = 512
private val FORBIDDEN_CID_CHARS = setOf('/', '\\', '?', '#', '<', '>', '"', '\'', ':')
