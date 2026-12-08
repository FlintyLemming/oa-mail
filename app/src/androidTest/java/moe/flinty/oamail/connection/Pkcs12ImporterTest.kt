package moe.flinty.oamail.connection

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.io.InputStream
import java.security.Signature
import java.util.concurrent.atomic.AtomicInteger
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Pkcs12ImporterTest {
    private val importer = Pkcs12Importer()

    @Test fun multipleAliasesRequireExplicitSelectionAndClearPasswords() {
        val first = TestCertificates.leaf()
        val second = TestCertificates.leaf(rsa = true)
        val bytes = TestCertificates.p12("first" to first, "second" to second)
        val password = password()
        val options = importer.inspect(bytes.inputStream(), password)
        assertEquals(setOf("first", "second"), options.map { it.alias }.toSet())
        assertTrue(options.all { it.subject.contains("test-client") && it.issuer.contains("test-ca") })
        assertTrue(options.all { it.notBefore < it.notAfter })
        assertTrue(password.all { it == '\u0000' })
        assertFalse(options.toString().contains("test-client"))
        val selectedPassword = password()
        val identity = importer.importSelected(bytes.inputStream(), selectedPassword, "second")
        assertEquals(second.chain.first(), identity.certificateChain.first())
        assertTrue(selectedPassword.all { it == '\u0000' })
        assertPair(identity)
        fails(Pkcs12Failure.AliasNotFound) { importer.importSelected(bytes.inputStream(), it, "unknown-secret") }
        fails(Pkcs12Failure.AliasNotFound) { importer.importSelected(bytes.inputStream(), it, "") }
    }

    @Test fun certificateOnlyAndWrongPasswordHaveDistinctFailures() {
        fails(Pkcs12Failure.NoPrivateKey) { importer.inspect(TestCertificates.p12(certificateOnly = true).inputStream(), it) }
        val bytes = TestCertificates.p12("client" to TestCertificates.leaf())
        val password = "wrong-secret".toCharArray()
        val error = assertThrows(Pkcs12ImportException::class.java) { importer.inspect(bytes.inputStream(), password) }
        assertEquals(Pkcs12Failure.WrongPassword, error.failure)
        assertSanitized(error)
        assertTrue(password.all { it == '\u0000' })
    }

    @Test fun corruptInputIsSanitizedAndPasswordIsCleared() {
        fails(Pkcs12Failure.Corrupt) { importer.inspect("not-a-p12-secret".byteInputStream(), it) }
        val bytes = TestCertificates.p12("client" to TestCertificates.leaf())
        fails(Pkcs12Failure.Corrupt) { importer.importSelected(bytes.copyOf(20).inputStream(), it, "client") }
    }

    @Test fun expiredAndFutureLeafAreDistinct() {
        val now = System.currentTimeMillis()
        listOf(
            TestCertificates.leaf(start = now - 120_000, end = now - 60_000) to Pkcs12Failure.Expired,
            TestCertificates.leaf(start = now + 60_000, end = now + 120_000) to Pkcs12Failure.NotYetValid,
        ).forEach { (entry, failure) ->
            val bytes = TestCertificates.p12("client" to entry)
            fails(failure) { importer.inspect(bytes.inputStream(), it) }
            fails(failure) { importer.importSelected(bytes.inputStream(), it, "client") }
        }
    }

    @Test fun actualInputBytesAreBoundedWithoutUsingAvailable() {
        val reads = AtomicInteger()
        val input = object : InputStream() {
            override fun available(): Int = 0
            override fun read(): Int { reads.incrementAndGet(); return 0 }
            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                reads.addAndGet(len)
                buffer.fill(0, off, off + len)
                return len
            }
        }
        fails(Pkcs12Failure.TooLarge) { importer.inspect(input, it) }
        assertEquals(16 * 1024 * 1024 + 1, reads.get())
    }

    @Test fun readFailureIsSanitizedAndPasswordCleared() {
        fails(Pkcs12Failure.ReadFailed) {
            importer.inspect(object : InputStream() {
                override fun read(): Int = throw IOException("provider-secret https://private/?token=secret")
            }, it)
        }
    }

    @Test fun clientAuthAnyAndAbsentEkuAreAcceptedWithOmittedRoot() {
        listOf("1.3.6.1.5.5.7.3.2", "2.5.29.37.0", null).forEach { eku ->
            val entry = TestCertificates.leaf(eku = eku)
            val bytes = TestCertificates.p12("client" to TestCertificates.Entry(entry.keyPair, entry.chain.take(1)))
            val identity = importer.importSelected(bytes.inputStream(), password(), "client")
            assertEquals(1, identity.certificateChain.size)
            assertTrue(identity.keyManagers().isNotEmpty())
            assertPair(identity)
        }
    }

    @Test fun selfIssuedRolloverCanBeInspectedAndImportedWithOmittedPredecessor() {
        val entry = TestCertificates.rolloverLeaf()
        val terminal = entry.chain.last()
        assertEquals(terminal.subjectX500Principal, terminal.issuerX500Principal)
        terminal.verify(TestCertificates.ca.keyPair.public)
        val selfVerifyError = assertThrows(java.security.GeneralSecurityException::class.java) {
            terminal.verify(terminal.publicKey)
        }
        assertTrue(
            selfVerifyError is java.security.SignatureException ||
                selfVerifyError is java.security.cert.CertificateException,
        )
        entry.chain.first().verify(terminal.publicKey)
        val bytes = TestCertificates.p12("client" to entry)
        val inspectionPassword = password()
        assertEquals(listOf("client"), importer.inspect(bytes.inputStream(), inspectionPassword).map { it.alias })
        assertTrue(inspectionPassword.all { it == '\u0000' })
        val selectedPassword = password()
        val identity = importer.importSelected(bytes.inputStream(), selectedPassword, "client")
        assertTrue(selectedPassword.all { it == '\u0000' })
        assertEquals(2, identity.certificateChain.size)
        assertEquals(entry.chain, identity.certificateChain)
        assertTrue(identity.keyManagers().isNotEmpty())
        assertPair(identity)
    }

    @Test fun rfc5280CriticalNameConstraintsAndCertificatePoliciesAreAccepted() {
        val entry = TestCertificates.rfc5280CriticalExtensionsLeaf()
        assertTrue(entry.chain[1].criticalExtensionOIDs.contains("2.5.29.30"))
        assertTrue(entry.chain[0].criticalExtensionOIDs.contains("2.5.29.32"))
        val bytes = TestCertificates.p12("client" to entry)
        assertEquals(listOf("client"), importer.inspect(bytes.inputStream(), password()).map { it.alias })
        val identity = importer.importSelected(bytes.inputStream(), password(), "client")
        assertEquals(2, identity.certificateChain.size)
        assertPair(identity)
    }

    @Test fun serverOnlyEkuCaLeafAndWrongKeyUsageAreRejected() {
        listOf(
            TestCertificates.leaf(eku = "1.3.6.1.5.5.7.3.1"),
            TestCertificates.leaf(isCa = true),
            TestCertificates.leaf(usage = org.bouncycastle.asn1.x509.KeyUsage.keyEncipherment),
        ).forEach { entry ->
            fails(Pkcs12Failure.Unsuitable) { importer.importSelected(TestCertificates.p12("client" to entry).inputStream(), it, "client") }
        }
    }

    @Test fun privateKeyMustCryptographicallyMatchLeaf() {
        val entry = TestCertificates.leaf()
        val other = TestCertificates.leaf()
        val bytes = TestCertificates.p12("client" to TestCertificates.Entry(other.keyPair, entry.chain))
        fails(Pkcs12Failure.Unsuitable) { importer.importSelected(bytes.inputStream(), it, "client") }
    }

    @Test fun chainRelationshipsSignaturesAndCaConstraintsAreChecked() {
        val entry = TestCertificates.leaf()
        val wrongSubject = HeldCertificate.Builder().commonName("other-ca").certificateAuthority(1).build()
        val wrongSignature = HeldCertificate.Builder().commonName("test-ca").certificateAuthority(1).build()
        val notCa = HeldCertificate.Builder().commonName("not-ca").build()
        val signedByNotCa = TestCertificates.leaf(issuer = notCa)
        listOf(
            entry.keyPair.private to listOf(entry.chain[0], wrongSubject.certificate),
            entry.keyPair.private to listOf(entry.chain[0], wrongSignature.certificate),
            signedByNotCa.keyPair.private to signedByNotCa.chain,
            entry.keyPair.private to listOf(entry.chain[0], entry.chain[1], entry.chain[1]),
        ).forEach { (key, chain) ->
            val error = assertThrows(Pkcs12ImportException::class.java) { TlsIdentity(key, chain) }
            assertEquals(Pkcs12Failure.Unsuitable, error.failure)
            assertSanitized(error)
        }
    }

    @Test fun wholeChainValidityIsChecked() {
        val now = System.currentTimeMillis()
        listOf(
            (now - 120_000 to now - 60_000) to Pkcs12Failure.Expired,
            (now + 60_000 to now + 120_000) to Pkcs12Failure.NotYetValid,
        ).forEach { (dates, failure) ->
            val ca = HeldCertificate.Builder().commonName("dated-ca").certificateAuthority(1)
                .validityInterval(dates.first, dates.second).build()
            val entry = TestCertificates.leaf(issuer = ca)
            assertThrows(java.security.cert.CertificateException::class.java) { ca.certificate.checkValidity() }
            val bytes = TestCertificates.p12("client" to entry)
            val platformStore = java.security.KeyStore.getInstance("PKCS12").apply { load(bytes.inputStream(), password()) }
            assertEquals("Platform chain length for $failure", 2, platformStore.getCertificateChain("client").size)
            fails(failure) { importer.importSelected(bytes.inputStream(), it, "client") }
        }
    }

    @Test fun intermediatesWorkWithoutRootButCaPathLimitsAreEnforced() {
        val root = HeldCertificate.Builder().commonName("root").certificateAuthority(0).build()
        val intermediate = HeldCertificate.Builder().commonName("intermediate").certificateAuthority(0)
            .signedBy(root).build()
        val entry = TestCertificates.leaf(issuer = intermediate)
        val omittedRoot = TestCertificates.p12("client" to entry)
        val identity = importer.importSelected(omittedRoot.inputStream(), password(), "client")
        assertEquals(2, identity.certificateChain.size)
        assertPair(identity)
        val tooDeep = TestCertificates.Entry(entry.keyPair, entry.chain + root.certificate)
        fails(Pkcs12Failure.Unsuitable) { importer.importSelected(TestCertificates.p12("client" to tooDeep).inputStream(), it, "client") }
        val notCa = HeldCertificate.Builder().commonName("not-ca").build()
        fails(Pkcs12Failure.Unsuitable) {
            importer.importSelected(TestCertificates.p12("client" to TestCertificates.leaf(issuer = notCa)).inputStream(), it, "client")
        }
    }

    @Test fun inspectionListsUsableEntriesButSelectionReportsInvalidEntry() {
        val now = System.currentTimeMillis()
        val bytes = TestCertificates.p12(
            "valid" to TestCertificates.leaf(),
            "expired" to TestCertificates.leaf(start = now - 120_000, end = now - 60_000),
        )
        assertEquals(listOf("valid"), importer.inspect(bytes.inputStream(), password()).map { it.alias })
        fails(Pkcs12Failure.Expired) { importer.importSelected(bytes.inputStream(), it, "expired") }
    }

    @Test fun inputIsClosedAndCloseFailuresCannotLeakOrRetainPassword() {
        val bytes = TestCertificates.p12("client" to TestCertificates.leaf())
        var closed = false
        val input = object : java.io.ByteArrayInputStream(bytes) {
            override fun close() { closed = true; super.close() }
        }
        importer.importSelected(input, password(), "client")
        assertTrue(closed)
        fails(Pkcs12Failure.ReadFailed) {
            importer.inspect(object : java.io.ByteArrayInputStream(bytes) {
                override fun close() { throw IOException("provider-secret") }
            }, it)
        }
    }

    @Test fun serializedIdentityIsIndependentOfP12AndBounded() {
        val bytes = TestCertificates.p12("client" to TestCertificates.leaf())
        val identity = importer.importSelected(bytes.inputStream(), password(), "client")
        bytes.fill(0)
        val encoded = identity.encode()
        val decoded = TlsIdentity.decode(encoded)
        assertPair(decoded)
        assertEquals(identity.certificateChain, decoded.certificateChain)
        assertEquals("TlsIdentity(redacted)", decoded.toString())
        listOf(encoded.copyOf(5), encoded + byteArrayOf(1), ByteArray(16 * 1024 * 1024 + 1)).forEach { bad ->
            val error = assertThrows(AppFailureException::class.java) { TlsIdentity.decode(bad) }
            assertEquals(AppFailure.KeyUnavailable, error.failure)
            assertSanitized(error)
        }
        encoded.fill(0)
    }

    private fun assertPair(identity: TlsIdentity) {
        val algorithm = if (identity.privateKey.algorithm == "RSA") "SHA256withRSA" else "SHA256withECDSA"
        val challenge = "independent-test-challenge".toByteArray()
        val signature = Signature.getInstance(algorithm).run {
            initSign(identity.privateKey); update(challenge); sign()
        }
        assertTrue(Signature.getInstance(algorithm).run {
            initVerify(identity.certificateChain.first()); update(challenge); verify(signature)
        })
    }

    private fun fails(expected: Pkcs12Failure, block: (CharArray) -> Any) {
        val password = password()
        val error = assertThrows(Pkcs12ImportException::class.java) { block(password) }
        assertEquals(expected, error.failure)
        assertTrue(password.all { it == '\u0000' })
        assertSanitized(error)
    }

    private fun assertSanitized(error: Throwable) {
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
        listOf("fixture-password", "wrong-secret", "provider-secret", "unknown-secret", "https://", "test-client")
            .forEach { assertFalse(error.stackTraceToString().contains(it)) }
    }

    private fun password() = "fixture-password".toCharArray()
}
