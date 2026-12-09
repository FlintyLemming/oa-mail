package moe.flinty.oamail.reader

import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB

/**
 * Thrown when untrusted MIME input exceeds decoded output, header, body text, part count,
 * or nesting depth security budgets. Intentionally uses a fixed message with zero payload echo.
 */
class MimeLimitException : RuntimeException("MIME security budget exceeded")

/**
 * Thrown when a text MIME part declares an explicit charset not supported by the runtime.
 * Intentionally uses a fixed message so untrusted header payloads never leak into diagnostics.
 */
class UnsupportedMimeCharsetException : RuntimeException("Unsupported MIME charset")

class MimeBudgets(
    val maxDecodedBytes: Long = DEFAULT_MAX_DECODED_BYTES,
    val maxParts: Int = DEFAULT_MAX_PARTS,
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    val maxTotalHeaderBytes: Long = DEFAULT_MAX_TOTAL_HEADER_BYTES,
    val maxSingleHeaderBytes: Long = DEFAULT_MAX_SINGLE_HEADER_BYTES,
    val maxBodyTextBytes: Long = DEFAULT_MAX_BODY_TEXT_BYTES,
) {
    init {
        require(maxDecodedBytes >= 0L) { "maxDecodedBytes must be non-negative" }
        require(maxParts >= 0) { "maxParts must be non-negative" }
        require(maxDepth >= 0) { "maxDepth must be non-negative" }
        require(maxTotalHeaderBytes >= 0L) { "maxTotalHeaderBytes must be non-negative" }
        require(maxSingleHeaderBytes >= 0L) { "maxSingleHeaderBytes must be non-negative" }
        require(maxBodyTextBytes >= 0L) { "maxBodyTextBytes must be non-negative" }
    }

    private var decoded = 0L
    private var parts = 0
    private var headerBytes = 0L

    val decodedBytesConsumed: Long get() = decoded
    val partsConsumed: Int get() = parts
    val headerBytesConsumed: Long get() = headerBytes

    fun consumeDecoded(bytes: Long) {
        if (bytes < 0L || bytes > maxDecodedBytes - decoded) {
            throw MimeLimitException()
        }
        decoded += bytes
    }

    fun enterPart(depth: Int) {
        if (depth < 0 || depth > maxDepth || parts >= maxParts) {
            throw MimeLimitException()
        }
        parts++
    }

    fun consumeHeader(bytes: Long) {
        if (bytes < 0L || bytes > maxSingleHeaderBytes || bytes > maxTotalHeaderBytes - headerBytes) {
            throw MimeLimitException()
        }
        headerBytes += bytes
    }

    companion object {
        const val DEFAULT_MAX_DECODED_BYTES: Long = 128L * MIB
        const val DEFAULT_MAX_PARTS: Int = 512
        const val DEFAULT_MAX_DEPTH: Int = 16
        const val DEFAULT_MAX_TOTAL_HEADER_BYTES: Long = 256L * KIB
        const val DEFAULT_MAX_SINGLE_HEADER_BYTES: Long = 16L * KIB
        const val DEFAULT_MAX_BODY_TEXT_BYTES: Long = 4L * MIB
    }
}
