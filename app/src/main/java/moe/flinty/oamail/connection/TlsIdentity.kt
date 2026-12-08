package moe.flinty.oamail.connection

import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Collections
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException

class TlsIdentity internal constructor(
    internal val privateKey: PrivateKey,
    certificateChain: List<X509Certificate>,
) {
    internal val certificateChain: List<X509Certificate> = Collections.unmodifiableList(certificateChain.toList())

    init {
        try {
            validate()
            keyManagers()
        } catch (_: CertificateExpiredException) {
            throw Pkcs12ImportException(Pkcs12Failure.Expired)
        } catch (_: CertificateNotYetValidException) {
            throw Pkcs12ImportException(Pkcs12Failure.NotYetValid)
        } catch (_: Exception) {
            throw Pkcs12ImportException(Pkcs12Failure.Unsuitable)
        }
    }

    private fun validate() {
        require(certificateChain.size in 1..MAX_CHAIN)
        require(certificateChain.distinct().size == certificateChain.size)
        certificateChain.forEach {
            it.checkValidity()
            require(it.encoded.size <= MAX_CERT_BYTES)
        }
        val leaf = certificateChain.first()
        require(leaf.basicConstraints == -1)
        require(leaf.keyUsage?.getOrNull(0) != false)
        require(leaf.extendedKeyUsage?.any { it == CLIENT_AUTH || it == ANY_EKU } != false)
        require(privateKey.format == "PKCS#8")
        require(privateKey.algorithm == leaf.publicKey.algorithm)
        val algorithm = when (privateKey.algorithm) {
            "RSA" -> "SHA256withRSA"
            "EC" -> "SHA256withECDSA"
            "DSA" -> "SHA256withDSA"
            else -> throw IllegalArgumentException()
        }
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
        var signed: ByteArray? = null
        try {
            signed = Signature.getInstance(algorithm).run {
                initSign(privateKey)
                update(challenge)
                sign()
            }
            require(Signature.getInstance(algorithm).run {
                initVerify(leaf.publicKey)
                update(challenge)
                verify(signed)
            })
        } finally {
            challenge.fill(0)
            signed?.fill(0)
        }
        certificateChain.zipWithNext().forEachIndexed { index, (child, issuer) ->
            require(child.issuerX500Principal == issuer.subjectX500Principal)
            require(issuer.basicConstraints >= 0)
            require(issuer.keyUsage?.getOrNull(5) != false)
            val subordinateCas = certificateChain.subList(1, index + 1).count {
                it.subjectX500Principal != it.issuerX500Principal
            }
            require(issuer.basicConstraints >= subordinateCas)
            child.verify(issuer.publicKey)
        }
    }

    internal fun keyManagers(): Array<KeyManager> {
        val password = CharArray(0)
        try {
            // Client credentials must not become server trust.
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("client", privateKey, password, certificateChain.toTypedArray())
            }
            return KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(store, password)
            }.keyManagers
        } catch (_: Exception) {
            throw AppFailureException(AppFailure.KeyUnavailable)
        } finally {
            password.fill('\u0000')
        }
    }

    internal fun encode(): ByteArray {
        var key: ByteArray? = null
        try {
            key = privateKey.encoded ?: throw IllegalArgumentException()
            require(key.size in 1..MAX_KEY_BYTES)
            return WipingBuffer().use { buffer ->
                DataOutputStream(buffer).use { output ->
                    output.writeInt(1)
                    output.writeByte(ALGORITHMS.indexOf(privateKey.algorithm))
                    output.writeInt(key.size)
                    output.write(key)
                    output.writeInt(certificateChain.size)
                    certificateChain.forEach {
                        val certificate = it.encoded
                        output.writeInt(certificate.size)
                        output.write(certificate)
                    }
                    require(buffer.size() <= MAX_IDENTITY_BYTES)
                    buffer.toByteArray()
                }
            }
        } catch (_: Exception) {
            throw AppFailureException(AppFailure.KeyUnavailable)
        } finally {
            key?.fill(0)
        }
    }

    internal companion object {
        private const val MAX_CHAIN = 16
        private const val MAX_KEY_BYTES = 64 * 1024
        private const val MAX_CERT_BYTES = 1024 * 1024
        private const val CLIENT_AUTH = "1.3.6.1.5.5.7.3.2"
        private const val ANY_EKU = "2.5.29.37.0"
        private val ALGORITHMS = listOf("RSA", "EC", "DSA")

        fun decode(encoded: ByteArray): TlsIdentity {
            val parsed = parseEncoded(encoded)
            return try {
                TlsIdentity(parsed.first, parsed.second)
            } catch (failure: Pkcs12ImportException) {
                if (failure.failure == Pkcs12Failure.Expired || failure.failure == Pkcs12Failure.NotYetValid) {
                    throw Pkcs12ImportException(failure.failure)
                }
                throw AppFailureException(AppFailure.KeyUnavailable)
            } catch (_: Exception) {
                throw AppFailureException(AppFailure.KeyUnavailable)
            }
        }

        fun decodeCertificateSummary(encoded: ByteArray): CertificateSummary {
            val leaf = parseEncoded(encoded).second.first()
            return CertificateSummary(
                leaf.subjectX500Principal.name,
                leaf.issuerX500Principal.name,
                leaf.notBefore.toInstant(),
                leaf.notAfter.toInstant(),
            )
        }

        private fun parseEncoded(encoded: ByteArray): Pair<PrivateKey, List<X509Certificate>> {
            var key: ByteArray? = null
            try {
                require(encoded.size <= MAX_IDENTITY_BYTES)
                return DataInputStream(encoded.inputStream()).use { input ->
                    require(input.readInt() == 1)
                    val algorithm = ALGORITHMS.getOrNull(input.readUnsignedByte()) ?: throw IllegalArgumentException()
                    key = input.readField(MAX_KEY_BYTES)
                    val privateKey = KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(key))
                    val count = input.readInt()
                    require(count in 1..MAX_CHAIN)
                    val factory = CertificateFactory.getInstance("X.509")
                    val chain = List(count) {
                        input.readField(MAX_CERT_BYTES).inputStream().use { certificateInput ->
                            val certificate = factory.generateCertificate(certificateInput) as X509Certificate
                            require(certificateInput.available() == 0)
                            certificate
                        }
                    }
                    require(input.read() == -1)
                    privateKey to chain
                }
            } catch (_: Exception) {
                throw AppFailureException(AppFailure.KeyUnavailable)
            } finally {
                key?.fill(0)
            }
        }

        private fun DataInputStream.readField(limit: Int): ByteArray {
            val length = readInt()
            require(length in 1..limit && length <= available())
            return ByteArray(length).also { readFully(it) }
        }
    }

    override fun toString(): String = "TlsIdentity(redacted)"
}
