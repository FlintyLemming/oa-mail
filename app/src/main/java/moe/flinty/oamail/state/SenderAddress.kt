package moe.flinty.oamail.state

import java.net.IDN
import java.util.Locale

private const val INVALID_SENDER = "Invalid sender address"
private const val MAX_LOCAL_PART_BYTES = 64
private const val MAX_DOMAIN_LENGTH = 253
private const val MAX_LABEL_LENGTH = 63
private const val MAX_ADDRESS_LENGTH = 320
private const val ATEXT_SYMBOLS = "!#\$%&'*+-/=?^_`{|}~"

/**
 * Normalizes a single already-parsed sender mailbox address.
 * Preserves the exact local part (case and plus-suffixes) while normalizing the domain
 * through IDNA ASCII conversion and lowercase folding.
 */
fun normalizeSenderAddress(address: String): String {
    require(address.isNotEmpty() && address.length <= MAX_ADDRESS_LENGTH) { INVALID_SENDER }
    require(address.none(::isForbiddenControlOrWhitespace)) { INVALID_SENDER }

    val atIndex = address.indexOf('@')
    require(atIndex > 0 && atIndex == address.lastIndexOf('@') && atIndex < address.lastIndex) {
        INVALID_SENDER
    }

    val localPart = address.substring(0, atIndex)
    val rawDomain = address.substring(atIndex + 1)

    validateLocalPart(localPart)
    val normalizedDomain = normalizeDomain(rawDomain)

    val normalized = "$localPart@$normalizedDomain"
    require(normalized.length <= MAX_ADDRESS_LENGTH) { INVALID_SENDER }
    return normalized
}

private fun validateLocalPart(localPart: String) {
    val utf8Size = localPart.toByteArray(Charsets.UTF_8).size
    require(utf8Size in 1..MAX_LOCAL_PART_BYTES) { INVALID_SENDER }
    require(!localPart.startsWith('.') && !localPart.endsWith('.') && !localPart.contains("..")) {
        INVALID_SENDER
    }
    require(localPart.all(::isAllowedLocalChar)) { INVALID_SENDER }
}

private fun normalizeDomain(rawDomain: String): String {
    require(rawDomain.isNotEmpty()) { INVALID_SENDER }
    require(!rawDomain.startsWith('.') && !rawDomain.endsWith('.') && !rawDomain.contains("..")) {
        INVALID_SENDER
    }
    require(rawDomain.none { it in FORBIDDEN_DOMAIN_CHARS }) { INVALID_SENDER }

    val asciiDomain = try {
        IDN.toASCII(rawDomain, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException(INVALID_SENDER)
    }

    require(asciiDomain.length in 1..MAX_DOMAIN_LENGTH) { INVALID_SENDER }
    require(!asciiDomain.startsWith('.') && !asciiDomain.endsWith('.')) { INVALID_SENDER }

    val labels = asciiDomain.split('.')
    require(labels.size >= 2) { INVALID_SENDER }
    require(labels.all(::isValidAsciiDomainLabel)) { INVALID_SENDER }
    // Reject bare IPv4-style all-numeric top-level labels.
    require(!labels.last().all { it in '0'..'9' }) { INVALID_SENDER }

    return asciiDomain
}

private fun isAllowedLocalChar(ch: Char): Boolean {
    if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch in ATEXT_SYMBOLS) {
        return true
    }
    return ch.code >= 0x80 && !isForbiddenControlOrWhitespace(ch)
}

private fun isValidAsciiDomainLabel(label: String): Boolean {
    if (label.length !in 1..MAX_LABEL_LENGTH) return false
    if (label.startsWith('-') || label.endsWith('-')) return false
    return label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
}

private fun isForbiddenControlOrWhitespace(ch: Char): Boolean =
    ch.isWhitespace() ||
        ch.code < 0x20 ||
        ch.code == 0x7f ||
        Character.isISOControl(ch) ||
        Character.getType(ch) == Character.FORMAT.toInt()

private val FORBIDDEN_DOMAIN_CHARS = setOf(
    '<', '>', '(', ')', '[', ']', '\\', ',', ';', ':', '"', '@', '/',
)
