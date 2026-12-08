package moe.flinty.oamail.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ApiBaseUrlTest {
    @Test
    fun retainsProxySubpathAndAddsApiOnce() {
        val cases = mapOf(
            "https://archive.example" to "https://archive.example/api/v1/",
            "https://archive.example/oa/" to "https://archive.example/oa/api/v1/",
            "https://archive.example/oa/api/v1" to "https://archive.example/oa/api/v1/",
            "https://archive.example/oa/api/v1///" to "https://archive.example/oa/api/v1/",
            "  HTTPS://ARCHIVE.EXAMPLE:443/oa/  " to "https://archive.example/oa/api/v1/",
            "https://archive.example:8443/oa" to "https://archive.example:8443/oa/api/v1/",
            "https://[::1]:8443/oa" to "https://[::1]:8443/oa/api/v1/",
        )
        cases.forEach { (input, expected) ->
            val normalized = normalizeApiBase(input)
            assertEquals(expected, normalized.toString())
            assertEquals(normalized, normalizeApiBase(normalized.toString()))
        }
    }

    @Test
    fun preservesEncodedSegmentsWithoutDecodingProxySeparators() {
        assertEquals(
            "https://archive.example/team%2Farchive/mail%20box/%25/api/v1/",
            normalizeApiBase("https://archive.example/team%2Farchive/mail%20box/%25/").toString(),
        )
        assertEquals(
            "https://archive.example/oa/%61pi/%76%31/",
            normalizeApiBase("https://archive.example/oa/%61pi/%76%31").toString(),
        )
        assertEquals(
            "https://archive.example/oa/api%2Fv1/api/v1/",
            normalizeApiBase("https://archive.example/oa/api%2Fv1").toString(),
        )
    }

    @Test
    fun endpointAndQueryBuildersRetainProxyPrefix() {
        val endpoint = normalizeApiBase("https://archive.example/oa%2Fproxy/")
            .newBuilder()
            .addPathSegment("users")
            .addPathSegment("profile")
            .addQueryParameter("page", "1")
            .build()
        assertEquals("https://archive.example/oa%2Fproxy/api/v1/users/profile?page=1", endpoint.toString())
    }

    @Test
    fun refusesUnsafeInputsIncludingUserinfoErasedByUrlCanonicalization() {
        listOf(
            "http://archive.example",
            "ftp://archive.example",
            "//archive.example",
            "https:archive.example",
            "https:///archive.example",
            "https://u:p@archive.example",
            "https://@archive.example",
            "https://:@archive.example",
            "https://u@archive.example",
            "https://:p@archive.example",
            "https://%75:%70@archive.example",
            "https://%40@archive.example",
            "https://user@@archive.example",
            "https://archive.example/?q=x",
            "https://archive.example/?",
            "https://archive.example/#x",
            "https://archive.example/#",
            "https://archive.example\\@other.example/",
            "https:\\archive.example",
            "https://arch\tive.example",
            "https://archive.example/oa\npath",
            "https://",
            "not a URL",
            "",
        ).forEach { input ->
            assertThrows(IllegalArgumentException::class.java) { normalizeApiBase(input) }
        }
    }

    @Test
    fun unsafeUrlExceptionsNeverRetainRawInput() {
        listOf(
            "https://user:fixture-password@archive.example/private?fixture-query#fixture-fragment",
            "https://fixture-password:invalid-port/fixture-query",
        ).forEach { input ->
            val failure = assertThrows(IllegalArgumentException::class.java) { normalizeApiBase(input) }
            assertNull(failure.cause)
            listOf("fixture-password", "fixture-query", "fixture-fragment", "archive.example")
                .forEach { assertFalse(failure.stackTraceToString().contains(it)) }
        }
    }
}
