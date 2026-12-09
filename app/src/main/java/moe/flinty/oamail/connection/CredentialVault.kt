package moe.flinty.oamail.connection

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException

internal data class VaultRecord(val name: String, val committed: Boolean, val pending: Boolean)

internal interface EncryptedRecords {
    fun seal(name: String, plaintext: ByteArray)
    fun open(name: String): ByteArray
    fun remove(name: String)
    fun exists(name: String): Boolean
    fun inventory(): List<VaultRecord>
    fun reset()
}

internal class VaultRecords(private val vault: CredentialVault) : EncryptedRecords {
    override fun seal(name: String, plaintext: ByteArray) = vault.seal(name, plaintext)
    override fun open(name: String): ByteArray = vault.open(name)
    override fun remove(name: String) = vault.remove(name)
    override fun exists(name: String): Boolean = vault.exists(name)
    override fun inventory(): List<VaultRecord> = vault.inventory()
    override fun reset() = vault.reset()
}

class CredentialVault(context: Context) {
    private val directory = File(context.noBackupFilesDir, "secure")
    private val keyAlias = "${context.packageName}.credentials.v1"
    @Volatile
    private var cachedKey: SecretKey? = null

    internal fun secretMutationVersion(): Long = Companion.secretMutationVersion.get()

    internal fun openWithVersion(name: String): Pair<ByteArray, Long> = locked(name) {
        openLocked(name) to Companion.secretMutationVersion.get()
    }

    internal fun loadOrCreateDatabaseSecretWithVersion(name: String): Pair<ByteArray, Long> = locked(name) {
        loadOrCreateDatabaseSecretLocked(name) to Companion.secretMutationVersion.get()
    }

    fun seal(name: String, plaintext: ByteArray): Unit = locked(name) {
        if (plaintext.size > MAX_IDENTITY_BYTES) throw AppFailureException(AppFailure.Limit)
        sealLocked(name, plaintext)
    }

    fun open(name: String): ByteArray = locked(name) { openLocked(name) }

    internal fun exists(name: String): Boolean = locked(name) {
        inventoryLocked().any { it.name == name }
    }

    internal fun inventory(): List<VaultRecord> = locked("inventory") { inventoryLocked() }

    private fun inventoryLocked(): List<VaultRecord> {
        val files = directory.listFiles() ?: throw AppFailureException(AppFailure.Storage)
        val artifacts = files.filter { it.name != LOCK_FILE }
        if (artifacts.any { !it.isFile || !it.canRead() }) throw AppFailureException(AppFailure.Storage)
        if (artifacts.isNotEmpty()) key(create = false)
        return artifacts.groupBy { it.name.removeSuffix(".bak").removeSuffix(".new") }.map { (name, entries) ->
            VaultRecord(name, entries.any { it.name == name || it.name == "$name.bak" },
                entries.any { it.name == "$name.new" })
        }
    }

    fun remove(name: String): Unit = locked(name) {
        try {
            AtomicFile(record(name)).delete()
            if (recordExists(name)) throw AppFailureException(AppFailure.Storage)
        } finally {
            Companion.secretMutationVersion.incrementAndGet()
        }
    }

    fun reset(): Unit = locked("reset") {
        cachedKey = null
        Companion.secretMutationVersion.incrementAndGet()
        val files = directory.listFiles() ?: throw AppFailureException(AppFailure.Storage)
        files.filter { it.name != LOCK_FILE }.forEach { entry ->
            if (!entry.deleteRecursively() || entry.exists()) throw AppFailureException(AppFailure.Storage)
        }
        val remaining = directory.list()?.filter { it != LOCK_FILE } ?: throw AppFailureException(AppFailure.Storage)
        if (remaining.isNotEmpty()) throw AppFailureException(AppFailure.Storage)
        crypto {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        }
    }

    fun loadOrCreateDatabaseSecret(name: String): ByteArray = locked(name) {
        loadOrCreateDatabaseSecretLocked(name)
    }

    private fun loadOrCreateDatabaseSecretLocked(name: String): ByteArray =
        if (committedRecordExists(name)) {
            val secret = openLocked(name)
            if (secret.size != 32) {
                secret.fill(0)
                throw AppFailureException(AppFailure.KeyUnavailable)
            }
            secret
        } else {
            val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
            try {
                sealLocked(name, secret)
                secret
            } catch (failure: Exception) {
                secret.fill(0)
                throw failure
            }
        }

    private fun sealLocked(name: String, plaintext: ByteArray) {
        if (listOf(name, "$name.bak", "$name.new").any { File(directory, it).isDirectory }) {
            throw AppFailureException(AppFailure.Storage)
        }
        val envelope = withKeyRetry(create = true) { key ->
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
            val nonce = cipher.iv
            require(nonce.size == NONCE_BYTES)
            val encrypted = cipher.doFinal(plaintext)
            WipingBuffer().use { buffer ->
                DataOutputStream(buffer).use { output ->
                    output.writeByte(1)
                    output.writeByte(nonce.size)
                    output.writeInt(encrypted.size)
                    output.write(nonce)
                    output.write(encrypted)
                    buffer.toByteArray()
                }
            }
        }
        val atomic = AtomicFile(record(name))
        var stream: FileOutputStream? = null
        try {
            stream = atomic.startWrite()
            stream.write(envelope)
            stream.flush()
            stream.fd.sync()
            atomic.finishWrite(stream)
            Companion.secretMutationVersion.incrementAndGet()
            if (!record(name).isFile || File(directory, "$name.new").exists() ||
                File(directory, "$name.bak").exists()) throw IOException()
        } catch (_: Exception) {
            if (stream != null) {
                try { atomic.failWrite(stream) } catch (_: Exception) { }
            }
            throw AppFailureException(AppFailure.Storage)
        } finally {
            try { stream?.close() } catch (_: Exception) { }
            envelope.fill(0)
        }
    }

    private fun openLocked(name: String): ByteArray {
        val hadCachedKey = cachedKey != null
        val initialKey = key(create = false)
        val envelope = try {
            DataInputStream(AtomicFile(record(name)).openRead()).use { input ->
                if (input.readUnsignedByte() != 1) throw AppFailureException(AppFailure.KeyUnavailable)
                val nonceLength = input.readUnsignedByte()
                val encryptedLength = input.readInt()
                if (nonceLength != NONCE_BYTES || encryptedLength !in TAG_BYTES..MAX_IDENTITY_BYTES + TAG_BYTES) {
                    throw AppFailureException(AppFailure.KeyUnavailable)
                }
                val nonce = ByteArray(nonceLength).also { input.readFully(it) }
                val encrypted = ByteArray(encryptedLength).also { input.readFully(it) }
                if (input.read() != -1) throw AppFailureException(AppFailure.KeyUnavailable)
                nonce to encrypted
            }
        } catch (_: EOFException) {
            throw AppFailureException(AppFailure.KeyUnavailable)
        } catch (_: FileNotFoundException) {
            throw AppFailureException(if (recordExists(name)) AppFailure.Storage else AppFailure.KeyUnavailable)
        }
        return try {
            decryptEnvelope(initialKey, name, envelope.first, envelope.second)
        } catch (failure: AppFailureException) {
            cachedKey = null
            if (!hadCachedKey || failure.failure != AppFailure.KeyUnavailable) {
                throw failure
            }
            val refreshedKey = key(create = false, forceRefresh = true)
            try {
                decryptEnvelope(refreshedKey, name, envelope.first, envelope.second)
            } catch (retryFailure: AppFailureException) {
                cachedKey = null
                throw retryFailure
            }
        }
    }

    private fun decryptEnvelope(
        key: SecretKey,
        name: String,
        nonce: ByteArray,
        encrypted: ByteArray,
    ): ByteArray = crypto {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        cipher.doFinal(encrypted)
    }

    private fun <T> withKeyRetry(create: Boolean, block: (SecretKey) -> T): T {
        val hadCachedKey = cachedKey != null
        val initialKey = key(create = create)
        return try {
            crypto { block(initialKey) }
        } catch (failure: AppFailureException) {
            cachedKey = null
            if (!hadCachedKey || failure.failure != AppFailure.KeyUnavailable) {
                throw failure
            }
            val refreshedKey = key(create = create, forceRefresh = true)
            try {
                crypto { block(refreshedKey) }
            } catch (retryFailure: AppFailureException) {
                cachedKey = null
                throw retryFailure
            }
        }
    }

    private fun key(create: Boolean, forceRefresh: Boolean = false): SecretKey {
        if (!forceRefresh) {
            cachedKey?.let { return it }
        }
        cachedKey = null
        val store = crypto { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
        if (crypto { store.containsAlias(keyAlias) }) {
            return crypto { store.getKey(keyAlias, null) as? SecretKey ?: throw IllegalStateException() }
                .also { cachedKey = it }
        }
        if (!create) throw AppFailureException(AppFailure.KeyUnavailable)
        val records = directory.list() ?: throw AppFailureException(AppFailure.Storage)
        if (records.any { it != LOCK_FILE }) throw AppFailureException(AppFailure.KeyUnavailable)
        return crypto {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build())
            }.generateKey()
        }.also { cachedKey = it }
    }

    private fun record(name: String) = File(directory, name)

    private fun recordExists(name: String): Boolean =
        listOf(name, "$name.bak", "$name.new").any { File(directory, it).exists() }

    private fun committedRecordExists(name: String): Boolean =
        File(directory, name).exists() || File(directory, "$name.bak").exists()

    private fun <T> locked(name: String, block: () -> T): T {
        try {
            if (!RECORD_NAME.matches(name)) throw AppFailureException(AppFailure.Storage)
            return synchronized(processLock) {
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw AppFailureException(AppFailure.Storage)
                // The file lock also protects Keystore initialization across app processes.
                RandomAccessFile(File(directory, LOCK_FILE), "rw").use { file ->
                    file.channel.use { channel -> channel.lock().use { block() } }
                }
            }
        } catch (failure: AppFailureException) {
            throw AppFailureException(failure.failure)
        } catch (_: Exception) {
            throw AppFailureException(AppFailure.Storage)
        }
    }

    private fun <T> crypto(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        throw AppFailureException(AppFailure.KeyUnavailable)
    }

    override fun toString(): String = "CredentialVault(redacted)"

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        const val LOCK_FILE = ".lock"
        val RECORD_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val processLock = Any()
        val secretMutationVersion = AtomicLong(0L)
    }
}
