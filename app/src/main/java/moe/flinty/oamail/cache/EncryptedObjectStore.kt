package moe.flinty.oamail.cache

import android.system.Os
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey

data class ObjectId(val value: String) {
    init {
        require(VALID_PATTERN.matches(value)) { "Invalid ObjectId format" }
    }

    companion object {
        private val VALID_PATTERN = Regex("[0-9a-f]{32,64}")
        private const val RANDOM_BYTES = 16
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )

        fun generate(random: SecureRandom = SecureRandom()): ObjectId {
            val bytes = ByteArray(RANDOM_BYTES)
            random.nextBytes(bytes)
            val chars = CharArray(bytes.size * 2)
            bytes.forEachIndexed { index, byte ->
                val unsigned = byte.toInt() and 0xFF
                chars[index * 2] = HEX_CHARS[unsigned ushr 4]
                chars[index * 2 + 1] = HEX_CHARS[unsigned and 0x0F]
            }
            return ObjectId(String(chars))
        }
    }
}

data class VerifiedObjectInfo(
    val id: ObjectId,
    val kind: CacheObjectKind,
    val plaintextLength: Long,
    val physicalBytes: Long,
)

class EncryptedObjectStore internal constructor(
    val identity: IdentityKey,
    private val vault: CredentialVault,
    private val cacheManager: DefaultCacheManager,
    internal val maxRecordIndex: Long = MAX_RECORD_INDEX,
    private val random: SecureRandom = SecureRandom(),
) {
    constructor(
        identity: IdentityKey,
        vault: CredentialVault,
        cacheManager: DefaultCacheManager,
    ) : this(
        identity = identity,
        vault = vault,
        cacheManager = cacheManager,
        maxRecordIndex = MAX_RECORD_INDEX,
        random = SecureRandom(),
    )

    init {
        require(cacheManager.identity == identity) { "EncryptedObjectStore identity mismatch" }
        require(maxRecordIndex in 0L..MAX_RECORD_INDEX) { "Invalid maxRecordIndex" }
    }

    private val kekSecretName: String = objectKekSecretName(identity)
    private val kekLock = Any()
    private var cachedKek: ByteArray? = null
    private var cachedKekVaultVersion: Long = -1L

    fun verifyAndCacheKek(requireExisting: Boolean) {
        synchronized(kekLock) {
            clearCachedKekLocked()
            if (!requireExisting && !vault.inventory().any { it.name == kekSecretName && it.committed }) {
                return
            }
            val (loaded, version) = vault.openWithVersion(kekSecretName)
            if (loaded.size != DEK_BYTES) {
                loaded.fill(0)
                throw AppFailureException(AppFailure.KeyUnavailable)
            }
            cachedKek = loaded
            cachedKekVaultVersion = version
        }
    }

    fun clearCachedKek() {
        synchronized(kekLock) {
            clearCachedKekLocked()
        }
    }

    private fun clearCachedKekLocked() {
        cachedKek?.fill(0)
        cachedKek = null
        cachedKekVaultVersion = -1L
    }

    private fun getOrLoadKekSpec(createIfMissing: Boolean): SecretKeySpec = synchronized(kekLock) {
        val currentVersion = vault.secretMutationVersion()
        val existing = cachedKek
        if (existing != null && cachedKekVaultVersion == currentVersion) {
            return@synchronized SecretKeySpec(existing, "AES")
        }
        clearCachedKekLocked()
        val (loaded, version) = if (createIfMissing) {
            vault.loadOrCreateDatabaseSecretWithVersion(kekSecretName)
        } else {
            vault.openWithVersion(kekSecretName)
        }
        if (loaded.size != DEK_BYTES) {
            loaded.fill(0)
            throw AppFailureException(AppFailure.KeyUnavailable)
        }
        cachedKek = loaded
        cachedKekVaultVersion = version
        SecretKeySpec(loaded, "AES")
    }

    fun objectFile(id: ObjectId): File =
        cacheManager.cacheFiles.resolveSafeRelative("${CacheFiles.OBJECTS_DIR_NAME}/${id.value}")

    suspend fun write(
        ticket: CacheTicket,
        kind: CacheObjectKind,
        source: InputStream,
    ): ObjectId {
        cacheManager.validateTicket(ticket)
        val id = ObjectId.generate(random)
        val stagingFile = cacheManager.cacheFiles.resolveSafeRelative(
            "${CacheFiles.STAGING_DIR_NAME}/stg-${id.value}",
        )
        val finalFile = objectFile(id)
        val kindCode = kindToCode(kind)

        val dek = ByteArray(DEK_BYTES).also { random.nextBytes(it) }
        val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also { random.nextBytes(it) }
        val wrapNonce = ByteArray(GCM_NONCE_BYTES).also { random.nextBytes(it) }
        val plaintextBuffer = ByteArray(MAX_RECORD_PLAINTEXT_BYTES)
        var writer: DefaultCacheManager.BudgetedFileWriter? = null
        var renamed = false

        try {
            val wrappedDek = withContext(Dispatchers.IO) {
                wrapDek(dek, id, kindCode, noncePrefix, wrapNonce)
            }
            val header = buildHeader(kindCode, noncePrefix, wrapNonce, wrappedDek)
            val dekKey = SecretKeySpec(dek, "AES")

            writer = cacheManager.openFileWriter(
                ticket = ticket,
                targetFile = stagingFile,
                extraDirectories = listOf(cacheManager.cacheFiles.objectsDir),
            )
            writer.writeChunk(header)

            var recordIndex = 0L
            var dataRecordCount = 0L
            var totalPlaintextBytes = 0L

            while (true) {
                currentCoroutineContext().ensureActive()
                val read = withContext(Dispatchers.IO) { readUpTo(source, plaintextBuffer) }
                if (read <= 0) break
                if (recordIndex > maxRecordIndex) {
                    throw AppFailureException(AppFailure.Limit)
                }
                val frame = encryptRecordFrame(
                    dekKey = dekKey,
                    id = id,
                    kindCode = kindCode,
                    noncePrefix = noncePrefix,
                    recordType = RECORD_TYPE_DATA,
                    recordIndex = recordIndex,
                    plaintext = plaintextBuffer,
                    plaintextLength = read,
                )
                writer.writeChunk(frame)
                dataRecordCount = Math.incrementExact(dataRecordCount)
                totalPlaintextBytes = Math.addExact(totalPlaintextBytes, read.toLong())
                recordIndex++
            }

            if (recordIndex > maxRecordIndex) {
                throw AppFailureException(AppFailure.Limit)
            }
            val trailerPlaintext = ByteBuffer.allocate(TRAILER_PLAINTEXT_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(dataRecordCount)
                .putLong(totalPlaintextBytes)
                .array()
            val trailerFrame = encryptRecordFrame(
                dekKey = dekKey,
                id = id,
                kindCode = kindCode,
                noncePrefix = noncePrefix,
                recordType = RECORD_TYPE_TRAILER,
                recordIndex = recordIndex,
                plaintext = trailerPlaintext,
                plaintextLength = TRAILER_PLAINTEXT_BYTES,
            )
            writer.writeChunk(trailerFrame)
            // Keep base slack reservation alive across atomic Os.rename so directory-entry growth is budgeted.
            writer.finishAndSync(releaseBaseReservation = false)

            // Validate ticket right before publishing to objects/ via same-filesystem atomic rename.
            cacheManager.validateTicket(ticket)
            withContext(Dispatchers.IO) {
                try {
                    Os.rename(stagingFile.absolutePath, finalFile.absolutePath)
                } catch (_: Exception) {
                    throw AppFailureException(AppFailure.Storage)
                }
            }
            renamed = true
            writer.releaseBaseReservation()
            writer = null
            cacheManager.reconcile()
            return id
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                writer?.abort()
                withContext(Dispatchers.IO) {
                    runCatching { if (stagingFile.exists()) stagingFile.delete() }
                    if (renamed) {
                        runCatching { if (finalFile.exists()) finalFile.delete() }
                    }
                }
                runCatching { cacheManager.reconcile() }
            }
            throw error
        } finally {
            dek.fill(0)
            plaintextBuffer.fill(0)
            noncePrefix.fill(0)
            wrapNonce.fill(0)
        }
    }

    /**
     * Opens [id] for streaming authenticated decryption.
     * Header and wrapped DEK are authenticated immediately; each subsequent <= 64 KiB record is
     * completely authenticated via [Cipher.doFinal] before delivering any plaintext byte to callers,
     * and the final trailer record is verified before EOF is returned.
     */
    fun open(id: ObjectId): InputStream = openInternal(id).first

    fun verify(id: ObjectId, expectedKind: CacheObjectKind? = null): VerifiedObjectInfo {
        val file = objectFile(id)
        val (stream, kind) = openInternal(id)
        var totalPlaintext = 0L
        stream.use { input ->
            if (expectedKind != null && kind != expectedKind) {
                throw AppFailureException(AppFailure.CorruptContent)
            }
            val discard = ByteArray(MAX_RECORD_PLAINTEXT_BYTES)
            try {
                while (true) {
                    val read = input.read(discard)
                    if (read == -1) break
                    totalPlaintext = Math.addExact(totalPlaintext, read.toLong())
                }
            } finally {
                discard.fill(0)
            }
        }
        val physicalBytes = cacheManager.cacheFiles.measureFileOrZeroIfMissing(file)
        return VerifiedObjectInfo(
            id = id,
            kind = kind,
            plaintextLength = totalPlaintext,
            physicalBytes = physicalBytes,
        )
    }

    fun deleteIfExists(id: ObjectId): Boolean {
        val file = objectFile(id)
        if (!cacheManager.cacheFiles.exists(file)) return false
        return file.delete()
    }

    private fun openInternal(id: ObjectId): Pair<InputStream, CacheObjectKind> {
        val file = objectFile(id)
        if (!cacheManager.cacheFiles.exists(file)) {
            throw AppFailureException(AppFailure.CorruptContent)
        }
        // Fail closed on symlinks or directories via CacheFiles' Os.lstat meter.
        cacheManager.cacheFiles.measureFileOrZeroIfMissing(file)
        val buffered = BufferedInputStream(FileInputStream(file), MAX_RECORD_PLAINTEXT_BYTES + 128)
        val dataInput = DataInputStream(buffered)
        var dek: ByteArray? = null
        try {
            val magic = ByteArray(MAGIC.size).also { dataInput.readFully(it) }
            if (!magic.contentEquals(MAGIC)) {
                throw AppFailureException(AppFailure.CorruptContent)
            }
            val version = dataInput.readByte()
            if (version != FORMAT_VERSION) {
                throw AppFailureException(AppFailure.CorruptContent)
            }
            val kindCode = dataInput.readByte()
            val kind = codeToKind(kindCode)
            val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also { dataInput.readFully(it) }
            val wrapNonce = ByteArray(GCM_NONCE_BYTES).also { dataInput.readFully(it) }
            val wrappedDekLen = dataInput.readUnsignedShort()
            if (wrappedDekLen != WRAPPED_DEK_BYTES) {
                throw AppFailureException(AppFailure.CorruptContent)
            }
            val wrappedDek = ByteArray(wrappedDekLen).also { dataInput.readFully(it) }
            val unwrappedDek = unwrapDek(wrappedDek, id, kindCode, noncePrefix, wrapNonce)
            dek = unwrappedDek
            val stream = AuthenticatedObjectInputStream(
                input = dataInput,
                id = id,
                kindCode = kindCode,
                noncePrefix = noncePrefix,
                dek = unwrappedDek,
            )
            return stream to kind
        } catch (failure: AppFailureException) {
            dek?.fill(0)
            runCatching { dataInput.close() }
            throw failure
        } catch (_: EOFException) {
            dek?.fill(0)
            runCatching { dataInput.close() }
            throw AppFailureException(AppFailure.CorruptContent)
        } catch (_: Exception) {
            dek?.fill(0)
            runCatching { dataInput.close() }
            throw AppFailureException(AppFailure.CorruptContent)
        }
    }

    private fun wrapDek(
        dek: ByteArray,
        id: ObjectId,
        kindCode: Byte,
        noncePrefix: ByteArray,
        wrapNonce: ByteArray,
    ): ByteArray {
        val kekKey = getOrLoadKekSpec(createIfMissing = true)
        return try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                kekKey,
                GCMParameterSpec(GCM_TAG_BITS, wrapNonce),
            )
            cipher.updateAAD(buildWrapAad(id, kindCode, noncePrefix))
            val wrapped = cipher.doFinal(dek)
            if (wrapped.size != WRAPPED_DEK_BYTES) {
                throw AppFailureException(AppFailure.Storage)
            }
            wrapped
        } catch (failure: AppFailureException) {
            throw failure
        } catch (_: GeneralSecurityException) {
            throw AppFailureException(AppFailure.KeyUnavailable)
        }
    }

    private fun unwrapDek(
        wrappedDek: ByteArray,
        id: ObjectId,
        kindCode: Byte,
        noncePrefix: ByteArray,
        wrapNonce: ByteArray,
    ): ByteArray {
        val kekKey = getOrLoadKekSpec(createIfMissing = false)
        return try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                kekKey,
                GCMParameterSpec(GCM_TAG_BITS, wrapNonce),
            )
            cipher.updateAAD(buildWrapAad(id, kindCode, noncePrefix))
            val unwrapped = cipher.doFinal(wrappedDek)
            if (unwrapped.size != DEK_BYTES) {
                unwrapped.fill(0)
                throw AppFailureException(AppFailure.CorruptContent)
            }
            unwrapped
        } catch (failure: AppFailureException) {
            throw failure
        } catch (_: GeneralSecurityException) {
            throw AppFailureException(AppFailure.CorruptContent)
        }
    }

    private fun buildHeader(
        kindCode: Byte,
        noncePrefix: ByteArray,
        wrapNonce: ByteArray,
        wrappedDek: ByteArray,
    ): ByteArray = ByteBuffer.allocate(HEADER_BYTES)
        .order(ByteOrder.BIG_ENDIAN)
        .put(MAGIC)
        .put(FORMAT_VERSION)
        .put(kindCode)
        .put(noncePrefix)
        .put(wrapNonce)
        .putShort(wrappedDek.size.toShort())
        .put(wrappedDek)
        .array()

    private fun encryptRecordFrame(
        dekKey: SecretKeySpec,
        id: ObjectId,
        kindCode: Byte,
        noncePrefix: ByteArray,
        recordType: Byte,
        recordIndex: Long,
        plaintext: ByteArray,
        plaintextLength: Int,
    ): ByteArray {
        val nonce = buildRecordNonce(noncePrefix, recordIndex)
        val aad = buildRecordAad(id, kindCode, recordType, recordIndex, plaintextLength)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, dekKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(plaintext, 0, plaintextLength)
        require(sealed.size == plaintextLength + GCM_TAG_BYTES)

        val frame = ByteBuffer.allocate(RECORD_FRAME_HEADER_BYTES + sealed.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(recordType)
            .putInt(recordIndex.toInt())
            .putInt(plaintextLength)
            .put(sealed)
            .array()
        nonce.fill(0)
        return frame
    }

    private fun readUpTo(source: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val count = source.read(buffer, offset, buffer.size - offset)
            if (count == -1) break
            offset += count
        }
        return offset
    }

    override fun toString(): String = "EncryptedObjectStore(redacted)"

    private class AuthenticatedObjectInputStream(
        private val input: DataInputStream,
        private val id: ObjectId,
        private val kindCode: Byte,
        private val noncePrefix: ByteArray,
        dek: ByteArray,
    ) : InputStream() {
        private val dekKey: SecretKeySpec = try {
            SecretKeySpec(dek, "AES")
        } finally {
            dek.fill(0)
        }
        private var currentPlaintext: ByteArray? = null
        private var currentOffset: Int = 0
        private var expectedRecordIndex: Long = 0L
        private var dataRecordCount: Long = 0L
        private var totalPlaintextBytes: Long = 0L
        private var trailerVerified: Boolean = false
        private var closed: Boolean = false

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) {
                throw IndexOutOfBoundsException("Invalid read bounds")
            }
            if (len == 0) return 0
            if (trailerVerified) return -1
            if (closed) throw AppFailureException(AppFailure.Storage)

            val active = currentPlaintext
            if (active != null && currentOffset < active.size) {
                val available = active.size - currentOffset
                val toCopy = minOf(len, available)
                System.arraycopy(active, currentOffset, b, off, toCopy)
                currentOffset += toCopy
                if (currentOffset >= active.size) {
                    active.fill(0)
                    currentPlaintext = null
                    currentOffset = 0
                }
                return toCopy
            }

            if (!loadAndAuthenticateNextRecord()) {
                return -1
            }
            val loaded = currentPlaintext ?: return -1
            val toCopy = minOf(len, loaded.size)
            System.arraycopy(loaded, 0, b, off, toCopy)
            currentOffset = toCopy
            if (currentOffset >= loaded.size) {
                loaded.fill(0)
                currentPlaintext = null
                currentOffset = 0
            }
            return toCopy
        }

        private fun loadAndAuthenticateNextRecord(): Boolean {
            try {
                if (expectedRecordIndex > MAX_RECORD_INDEX) {
                    failCorrupt()
                }
                val recordType = input.readByte()
                val rawIndex = input.readInt().toLong() and 0xFFFF_FFFFL
                val plaintextLength = input.readInt()
                if (rawIndex != expectedRecordIndex) {
                    failCorrupt()
                }

                when (recordType) {
                    RECORD_TYPE_DATA -> {
                        if (plaintextLength !in 1..MAX_RECORD_PLAINTEXT_BYTES) {
                            failCorrupt()
                        }
                        val sealed = ByteArray(plaintextLength + GCM_TAG_BYTES)
                        input.readFully(sealed)
                        val decrypted = decryptAndVerify(
                            recordType = RECORD_TYPE_DATA,
                            recordIndex = expectedRecordIndex,
                            plaintextLength = plaintextLength,
                            sealed = sealed,
                        )
                        if (decrypted.size != plaintextLength) {
                            decrypted.fill(0)
                            failCorrupt()
                        }
                        dataRecordCount = Math.incrementExact(dataRecordCount)
                        totalPlaintextBytes = Math.addExact(totalPlaintextBytes, plaintextLength.toLong())
                        expectedRecordIndex++
                        currentPlaintext = decrypted
                        currentOffset = 0
                        return true
                    }

                    RECORD_TYPE_TRAILER -> {
                        if (plaintextLength != TRAILER_PLAINTEXT_BYTES) {
                            failCorrupt()
                        }
                        val sealed = ByteArray(TRAILER_PLAINTEXT_BYTES + GCM_TAG_BYTES)
                        input.readFully(sealed)
                        val trailerBytes = decryptAndVerify(
                            recordType = RECORD_TYPE_TRAILER,
                            recordIndex = expectedRecordIndex,
                            plaintextLength = TRAILER_PLAINTEXT_BYTES,
                            sealed = sealed,
                        )
                        try {
                            if (trailerBytes.size != TRAILER_PLAINTEXT_BYTES) {
                                failCorrupt()
                            }
                            val bb = ByteBuffer.wrap(trailerBytes).order(ByteOrder.BIG_ENDIAN)
                            val committedCount = bb.getLong()
                            val committedBytes = bb.getLong()
                            if (committedCount != dataRecordCount || committedBytes != totalPlaintextBytes) {
                                failCorrupt()
                            }
                            // Any unexpected trailing bytes after the authenticated trailer MUST fail.
                            if (input.read() != -1) {
                                failCorrupt()
                            }
                        } finally {
                            trailerBytes.fill(0)
                        }
                        trailerVerified = true
                        close()
                        return false
                    }

                    else -> failCorrupt()
                }
            } catch (failure: AppFailureException) {
                close()
                throw failure
            } catch (_: Exception) {
                close()
                throw AppFailureException(AppFailure.CorruptContent)
            }
        }

        private fun decryptAndVerify(
            recordType: Byte,
            recordIndex: Long,
            plaintextLength: Int,
            sealed: ByteArray,
        ): ByteArray {
            val nonce = buildRecordNonce(noncePrefix, recordIndex)
            return try {
                val aad = buildRecordAad(id, kindCode, recordType, recordIndex, plaintextLength)
                val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, dekKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
                cipher.updateAAD(aad)
                cipher.doFinal(sealed)
            } catch (_: GeneralSecurityException) {
                throw AppFailureException(AppFailure.CorruptContent)
            } finally {
                nonce.fill(0)
            }
        }

        private fun failCorrupt(): Nothing {
            close()
            throw AppFailureException(AppFailure.CorruptContent)
        }

        override fun close() {
            if (closed) return
            closed = true
            currentPlaintext?.fill(0)
            currentPlaintext = null
            noncePrefix.fill(0)
            runCatching { input.close() }
        }
    }

    companion object {
        private val MAGIC = byteArrayOf('O'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte())
        private const val FORMAT_VERSION: Byte = 1
        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val OBJECT_KEK_SECRET_PREFIX = "obj_kek_"

        const val DEK_BYTES: Int = 32
        const val NONCE_PREFIX_BYTES: Int = 8
        const val GCM_NONCE_BYTES: Int = 12
        const val GCM_TAG_BYTES: Int = 16
        const val GCM_TAG_BITS: Int = 128
        const val WRAPPED_DEK_BYTES: Int = DEK_BYTES + GCM_TAG_BYTES // 48
        const val HEADER_BYTES: Int = 4 + 1 + 1 + NONCE_PREFIX_BYTES + GCM_NONCE_BYTES + 2 + WRAPPED_DEK_BYTES // 76
        const val RECORD_FRAME_HEADER_BYTES: Int = 1 + 4 + 4 // type + recordIndex + plaintextLength = 9
        const val MAX_RECORD_PLAINTEXT_BYTES: Int = 65_536
        const val TRAILER_PLAINTEXT_BYTES: Int = 16
        const val MAX_RECORD_INDEX: Long = 0xFFFF_FFFFL

        private const val RECORD_TYPE_DATA: Byte = 1
        private const val RECORD_TYPE_TRAILER: Byte = 2

        fun objectKekSecretName(identity: IdentityKey): String =
            OBJECT_KEK_SECRET_PREFIX + DatabaseFactory.identityStorageHash(identity)

        private fun kindToCode(kind: CacheObjectKind): Byte = when (kind) {
            CacheObjectKind.MIME -> 1
            CacheObjectKind.HTML -> 2
            CacheObjectKind.TEXT -> 3
            CacheObjectKind.CID -> 4
            CacheObjectKind.ATTACHMENT -> 5
            CacheObjectKind.SHARE -> 6
            CacheObjectKind.TEMP -> 7
        }

        private fun codeToKind(code: Byte): CacheObjectKind = when (code.toInt()) {
            1 -> CacheObjectKind.MIME
            2 -> CacheObjectKind.HTML
            3 -> CacheObjectKind.TEXT
            4 -> CacheObjectKind.CID
            5 -> CacheObjectKind.ATTACHMENT
            6 -> CacheObjectKind.SHARE
            7 -> CacheObjectKind.TEMP
            else -> throw AppFailureException(AppFailure.CorruptContent)
        }

        private fun buildRecordNonce(noncePrefix: ByteArray, recordIndex: Long): ByteArray {
            val nonce = ByteArray(GCM_NONCE_BYTES)
            System.arraycopy(noncePrefix, 0, nonce, 0, NONCE_PREFIX_BYTES)
            nonce[8] = (recordIndex ushr 24).toByte()
            nonce[9] = (recordIndex ushr 16).toByte()
            nonce[10] = (recordIndex ushr 8).toByte()
            nonce[11] = recordIndex.toByte()
            return nonce
        }

        private fun buildWrapAad(id: ObjectId, kindCode: Byte, noncePrefix: ByteArray): ByteArray {
            val idBytes = id.value.toByteArray(Charsets.UTF_8)
            return ByteBuffer.allocate(MAGIC.size + 1 + 4 + idBytes.size + 1 + NONCE_PREFIX_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .put(MAGIC)
                .put(FORMAT_VERSION)
                .putInt(idBytes.size)
                .put(idBytes)
                .put(kindCode)
                .put(noncePrefix)
                .array()
        }

        private fun buildRecordAad(
            id: ObjectId,
            kindCode: Byte,
            recordType: Byte,
            recordIndex: Long,
            plaintextLength: Int,
        ): ByteArray {
            val idBytes = id.value.toByteArray(Charsets.UTF_8)
            return ByteBuffer.allocate(MAGIC.size + 1 + 4 + idBytes.size + 1 + 1 + 4 + 4)
                .order(ByteOrder.BIG_ENDIAN)
                .put(MAGIC)
                .put(FORMAT_VERSION)
                .putInt(idBytes.size)
                .put(idBytes)
                .put(kindCode)
                .put(recordType)
                .putInt(recordIndex.toInt())
                .putInt(plaintextLength)
                .array()
        }
    }
}
