package moe.flinty.oamail.connection

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.security.cert.X509Certificate
import java.time.Instant

class CertificateOption(
    val alias: String,
    val subject: String,
    val issuer: String,
    val notBefore: Instant,
    val notAfter: Instant,
) {
    override fun toString(): String = "CertificateOption(redacted)"
}

enum class Pkcs12Failure {
    WrongPassword, NoPrivateKey, Expired, NotYetValid, Corrupt, Unsuitable,
    AliasNotFound, TooLarge, ReadFailed,
}

class Pkcs12ImportException(val failure: Pkcs12Failure) : IOException(when (failure) {
    Pkcs12Failure.WrongPassword -> "Incorrect PKCS12 password or failed integrity check"
    Pkcs12Failure.NoPrivateKey -> "No private-key entry in PKCS12"
    Pkcs12Failure.Expired -> "Client certificate chain has expired"
    Pkcs12Failure.NotYetValid -> "Client certificate chain is not yet valid"
    Pkcs12Failure.Corrupt -> "Invalid or unsupported PKCS12 content"
    Pkcs12Failure.Unsuitable -> "Key or certificate chain is unsuitable for client authentication"
    Pkcs12Failure.AliasNotFound -> "Select an available private-key alias"
    Pkcs12Failure.TooLarge -> "PKCS12 exceeds the 16 MiB limit"
    Pkcs12Failure.ReadFailed -> "Unable to read PKCS12 input"
})

class Pkcs12Importer {
    fun inspect(input: InputStream, password: CharArray): List<CertificateOption> = withStore(input, password) { store ->
        val options = mutableListOf<CertificateOption>()
        var rejected: Pkcs12Failure? = null
        privateAliases(store).forEach { alias ->
            try {
                val leaf = identity(store, password, alias).certificateChain.first()
                options += CertificateOption(alias, leaf.subjectX500Principal.name, leaf.issuerX500Principal.name,
                    leaf.notBefore.toInstant(), leaf.notAfter.toInstant())
            } catch (failure: Pkcs12ImportException) {
                if (rejected == null) rejected = failure.failure
            }
        }
        if (options.isEmpty()) throw Pkcs12ImportException(rejected ?: Pkcs12Failure.NoPrivateKey)
        options
    }

    fun importSelected(input: InputStream, password: CharArray, alias: String): TlsIdentity =
        withStore(input, password) { store ->
            val aliases = privateAliases(store)
            if (alias !in aliases) throw Pkcs12ImportException(Pkcs12Failure.AliasNotFound)
            identity(store, password, alias)
        }

    private fun privateAliases(store: KeyStore): List<String> = store.aliases().toList()
        .filter { store.entryInstanceOf(it, KeyStore.PrivateKeyEntry::class.java) }
        .sorted().also { if (it.isEmpty()) throw Pkcs12ImportException(Pkcs12Failure.NoPrivateKey) }

    private fun identity(store: KeyStore, password: CharArray, alias: String): TlsIdentity {
        val protection = KeyStore.PasswordProtection(password)
        try {
            val entry = store.getEntry(alias, protection) as? KeyStore.PrivateKeyEntry
                ?: throw Pkcs12ImportException(Pkcs12Failure.NoPrivateKey)
            val chain = entry.certificateChain.map {
                it as? X509Certificate ?: throw Pkcs12ImportException(Pkcs12Failure.Unsuitable)
            }
            return TlsIdentity(entry.privateKey, chain)
        } finally {
            protection.destroy()
        }
    }

    private fun <T> withStore(input: InputStream, password: CharArray, block: (KeyStore) -> T): T {
        var bytes: ByteArray? = null
        try {
            bytes = try {
                input.use { readBounded(it) }
            } catch (failure: Pkcs12ImportException) {
                throw Pkcs12ImportException(failure.failure)
            } catch (_: Exception) {
                throw Pkcs12ImportException(Pkcs12Failure.ReadFailed)
            }
            val store = KeyStore.getInstance("PKCS12")
            bytes.inputStream().use { store.load(it, password) }
            return block(store)
        } catch (failure: Pkcs12ImportException) {
            throw Pkcs12ImportException(failure.failure)
        } catch (failure: Exception) {
            throw Pkcs12ImportException(if (passwordFailure(failure)) Pkcs12Failure.WrongPassword else Pkcs12Failure.Corrupt)
        } finally {
            bytes?.fill(0)
            password.fill('\u0000')
        }
    }

    private fun readBounded(input: InputStream): ByteArray {
        val buffer = ByteArray(8192)
        return WipingBuffer().use { output ->
            try {
                while (true) {
                    val count = input.read(buffer, 0, minOf(buffer.size, MAX_IDENTITY_BYTES + 1 - output.size()))
                    if (count < 0) break
                    if (count == 0) {
                        val next = input.read()
                        if (next < 0) break
                        output.write(next)
                    } else {
                        output.write(buffer, 0, count)
                    }
                    if (output.size() > MAX_IDENTITY_BYTES) throw Pkcs12ImportException(Pkcs12Failure.TooLarge)
                }
                output.toByteArray()
            } finally {
                buffer.fill(0)
            }
        }
    }

    private fun passwordFailure(error: Exception): Boolean {
        var current: Throwable? = error
        repeat(8) {
            val failure = current ?: return false
            if (failure is UnrecoverableKeyException) return true
            // Android's PKCS12 provider reports MAC failures without a typed cause.
            if (failure is IOException && failure.message == "PKCS12 key store mac invalid - wrong password or corrupted file.") return true
            current = failure.cause
        }
        return false
    }

    override fun toString(): String = "Pkcs12Importer(redacted)"
}

internal const val MAX_IDENTITY_BYTES = 16 * 1024 * 1024

internal class WipingBuffer : ByteArrayOutputStream() {
    override fun close() {
        buf.fill(0)
        reset()
    }
}
