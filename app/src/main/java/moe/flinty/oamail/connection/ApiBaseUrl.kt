package moe.flinty.oamail.connection

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun normalizeApiBase(input: String): HttpUrl {
    val text = input.trim()
    // Check raw input because HttpUrl erases empty userinfo and tolerates unsafe characters.
    require(text.startsWith("https://", ignoreCase = true) &&
        text.none { it == '\\' || it.code < 0x20 || it.code == 0x7f }) { INVALID_BASE }
    val authority = text.substring(8).takeWhile { it != '/' && it != '?' && it != '#' }
    require(authority.isNotEmpty() && '@' !in authority) { INVALID_BASE }
    val url = text.toHttpUrlOrNull()
    require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
        url.query == null && url.fragment == null) { INVALID_BASE }

    val encoded = url.encodedPathSegments.toMutableList()
    val decoded = url.pathSegments.toMutableList()
    while (encoded.lastOrNull() == "") {
        encoded.removeAt(encoded.lastIndex)
        decoded.removeAt(decoded.lastIndex)
    }
    if (decoded.takeLast(2) != listOf("api", "v1")) encoded.addAll(listOf("api", "v1"))
    return url.newBuilder().encodedPath("/" + encoded.joinToString("/") + "/").build()
}

private const val INVALID_BASE = "Invalid API base URL"
