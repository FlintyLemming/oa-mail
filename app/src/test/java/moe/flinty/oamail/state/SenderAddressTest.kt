package moe.flinty.oamail.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SenderAddressTest {
    @Test
    fun localPartCaseAndPlusSuffixArePreservedWhileDomainIsLowercased() {
        val upper = normalizeSenderAddress("Alice@Example.TEST")
        val lower = normalizeSenderAddress("alice@Example.TEST")
        val plus = normalizeSenderAddress("alice+news@EXAMPLE.TEST")

        assertEquals("Alice@example.test", upper)
        assertEquals("alice@example.test", lower)
        assertEquals("alice+news@example.test", plus)
        assertNotEquals(upper, lower)
        assertNotEquals(lower, plus)
    }

    @Test
    fun idnaDomainsNormalizeToLowercaseAsciiPunycode() {
        assertEquals(
            "Alice@xn--mnchen-3ya.example",
            normalizeSenderAddress("Alice@M\u00dcNCHEN.EXAMPLE"),
        )
        assertEquals(
            normalizeSenderAddress("Alice@m\u00fcnchen.example"),
            normalizeSenderAddress("Alice@M\u00dcNCHEN.EXAMPLE"),
        )
        assertEquals(
            "sender@xn--fsqu00a.xn--0zwm56d",
            normalizeSenderAddress("sender@\u4f8b\u5b50.\u6d4b\u8bd5"),
        )
    }

    @Test
    fun rejectsDisplayNamesMultipleAddressesAndAngleBrackets() {
        val rejected = listOf(
            "Alice <alice@example.test>",
            "\"Alice\" <alice@example.test>",
            "<alice@example.test>",
            "alice@example.test (Alice)",
            "alice@example.test, bob@example.test",
            "alice@example.test,bob@example.test",
            "alice@example.test;bob@example.test",
            "a@b@example.test",
        )
        rejected.forEach { raw ->
            val error = assertThrows("Should reject: $raw", IllegalArgumentException::class.java) {
                normalizeSenderAddress(raw)
            }
            assertFalse("Error message must not leak raw address", error.message.orEmpty().contains("example.test"))
        }
    }

    @Test
    fun rejectsEmptyPartsWhitespaceControlCharsAndMalformedLocalParts() {
        val rejected = listOf(
            "",
            "   ",
            "@example.test",
            "alice@",
            "alice",
            " alice@example.test",
            "alice@example.test ",
            "alice @example.test",
            "alice@exam ple.test",
            "alice@example.test\n",
            "alice\t@example.test",
            "alice\u0000@example.test",
            ".alice@example.test",
            "alice.@example.test",
            "a..b@example.test",
            "${"a".repeat(65)}@example.test",
        )
        rejected.forEach { raw ->
            assertThrows("Should reject: $raw", IllegalArgumentException::class.java) {
                normalizeSenderAddress(raw)
            }
        }
    }

    @Test
    fun rejectsTrailingDotsSingleLabelAndInvalidIdnaDomains() {
        val rejected = listOf(
            "alice@example.test.",
            "alice@.example.test",
            "alice@exam..ple.test",
            "alice@-example.test",
            "alice@example-.test",
            "alice@example_bad.test",
            "alice@localhost",
            "alice@127.0.0.1",
            "alice@[127.0.0.1]",
            "alice@example\u3002",
            "alice@${"a".repeat(64)}.test",
            "alice@${("a".repeat(50) + ".").repeat(6)}test",
        )
        rejected.forEach { raw ->
            assertThrows("Should reject: $raw", IllegalArgumentException::class.java) {
                normalizeSenderAddress(raw)
            }
        }
    }
}
