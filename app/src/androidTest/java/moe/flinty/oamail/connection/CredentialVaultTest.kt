package moe.flinty.oamail.connection

import android.content.Context
import android.content.ContextWrapper
import androidx.core.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CredentialVaultTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var vault: CredentialVault
    private lateinit var alias: String
    private val secure get() = File(root, "secure")

    @Before fun isolate() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val id = "vaulttest-${UUID.randomUUID()}"
        root = File(base.noBackupFilesDir, id)
        context = object : ContextWrapper(base) {
            override fun getNoBackupFilesDir(): File = root
            override fun getPackageName(): String = "${base.packageName}.$id"
        }
        alias = "${context.packageName}.credentials.v1"
        vault = CredentialVault(context)
    }

    @After fun cleanOnlyTestData() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        root.deleteRecursively()
    }

    @Test fun encryptedValueRoundTripsWithoutPlaintextAtRest() {
        val secret = "unit-test-api-key-unique-secret".toByteArray()
        vault.seal("credential", secret)
        assertArrayEquals(secret, CredentialVault(context).open("credential"))
        assertFalse(secure.walkTopDown().filter { it.isFile }.any {
            it.readBytes().toString(Charsets.ISO_8859_1).contains(secret.toString(Charsets.UTF_8))
        })
        val previous = record("credential").readBytes()
        vault.seal("credential", secret)
        assertFalse(previous.contentEquals(record("credential").readBytes()))
        assertFalse(vault.toString().contains(context.packageName))
    }

    @Test fun tagTamperingDoesNotResetOrDamageOtherRecords() {
        vault.seal("bad", byteArrayOf(1, 2, 3))
        vault.seal("good", byteArrayOf(4, 5, 6))
        val bytes = record("bad").readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        record("bad").writeBytes(bytes)
        failure(AppFailure.KeyUnavailable) { vault.open("bad") }
        failure(AppFailure.KeyUnavailable) { vault.loadOrCreateDatabaseSecret("bad") }
        assertArrayEquals(bytes, record("bad").readBytes())
        assertArrayEquals(byteArrayOf(4, 5, 6), vault.open("good"))
    }

    @Test fun aadRejectsRecordNameSwap() {
        vault.seal("first", byteArrayOf(1))
        vault.seal("second", byteArrayOf(2))
        record("first").copyTo(record("second"), overwrite = true)
        failure(AppFailure.KeyUnavailable) { vault.open("second") }
        assertArrayEquals(byteArrayOf(1), vault.open("first"))
    }

    @Test fun lostKeyNeverSilentlyRecreatesCredentialsOrDatabaseSecret() {
        vault.seal("credential", byteArrayOf(7))
        vault.loadOrCreateDatabaseSecret("database")
        val old = record("credential").readBytes()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.deleteEntry(alias)
        val reopened = CredentialVault(context)
        failure(AppFailure.KeyUnavailable) { reopened.open("credential") }
        failure(AppFailure.KeyUnavailable) { reopened.seal("new", byteArrayOf(9)) }
        failure(AppFailure.KeyUnavailable) { reopened.loadOrCreateDatabaseSecret("database") }
        failure(AppFailure.KeyUnavailable) { reopened.loadOrCreateDatabaseSecret("new-database") }
        assertFalse(store.containsAlias(alias))
        assertArrayEquals(old, record("credential").readBytes())
    }

    @Test fun resetRemovesAllArtifactsAndKeystoreAliasSoVaultCanBeReinitialized() {
        vault.seal("credential", byteArrayOf(7))
        vault.loadOrCreateDatabaseSecret("database")
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.deleteEntry(alias)
        failure(AppFailure.KeyUnavailable) { CredentialVault(context).open("credential") }

        CredentialVault(context).reset()
        assertFalse(store.containsAlias(alias))
        assertTrue(secure.listFiles().orEmpty().all { it.name == ".lock" })

        val reopened = CredentialVault(context)
        reopened.seal("credential", byteArrayOf(9, 8, 7))
        assertArrayEquals(byteArrayOf(9, 8, 7), reopened.open("credential"))
        assertEquals(32, reopened.loadOrCreateDatabaseSecret("database").size)
    }

    @Test fun databaseSecretIsRandomStableAndStoredOnlyWrapped() {
        val first = vault.loadOrCreateDatabaseSecret("first")
        assertEquals(32, first.size)
        assertTrue(first.any { it != 0.toByte() })
        assertArrayEquals(first, CredentialVault(context).loadOrCreateDatabaseSecret("first"))
        val second = vault.loadOrCreateDatabaseSecret("second")
        assertFalse(first.contentEquals(second))
        assertFalse(record("first").readBytes().asList().windowed(32).any { it == first.asList() })
        vault.seal("short", byteArrayOf(1))
        failure(AppFailure.KeyUnavailable) { vault.loadOrCreateDatabaseSecret("short") }
    }

    @Test fun removeIsIdempotentAndDoesNotRemoveOtherRecords() {
        vault.seal("first", byteArrayOf(1))
        vault.seal("second", byteArrayOf(2))
        vault.remove("first")
        vault.remove("first")
        failure(AppFailure.KeyUnavailable) { vault.open("first") }
        assertArrayEquals(byteArrayOf(2), vault.open("second"))
    }

    @Test fun unsafeRecordNamesCannotEscapeSecureDirectory() {
        listOf("../escape", "/absolute", "C:\\secret", "a/b", ".", "", "a.b", "x".repeat(129)).forEach { name ->
            failure(AppFailure.Storage) { vault.seal(name, byteArrayOf(1)) }
            failure(AppFailure.Storage) { vault.open(name) }
            failure(AppFailure.Storage) { vault.remove(name) }
            failure(AppFailure.Storage) { vault.loadOrCreateDatabaseSecret(name) }
        }
        assertFalse(File(root, "escape").exists())
    }

    @Test fun storageFailureIsNotReportedAsSuccess() {
        assertTrue(root.mkdirs())
        secure.writeBytes(byteArrayOf(1))
        failure(AppFailure.Storage) { vault.seal("record", byteArrayOf(1)) }
        failure(AppFailure.Storage) { vault.loadOrCreateDatabaseSecret("record") }
    }

    @Test fun interruptedAtomicReplacementPreservesCommittedValue() {
        vault.seal("record", byteArrayOf(1, 2, 3))
        val atomic = AtomicFile(record("record"))
        val output = atomic.startWrite()
        output.write(byteArrayOf(99))
        atomic.failWrite(output)
        assertArrayEquals(byteArrayOf(1, 2, 3), vault.open("record"))
        val abandoned = atomic.startWrite()
        abandoned.write(byteArrayOf(99))
        abandoned.close()
        assertArrayEquals(byteArrayOf(1, 2, 3), vault.open("record"))
    }

    @Test fun loadOrCreateDatabaseSecretRecoversFromInterruptedFirstWriteWithoutLosingKeyProtection() {
        vault.seal("existing", byteArrayOf(1))
        val abandoned = AtomicFile(record("database")).startWrite()
        abandoned.write(byteArrayOf(1, 12, 0))
        abandoned.close()
        assertFalse(record("database").exists())
        assertTrue(File(secure, "database.new").exists())

        val secret = vault.loadOrCreateDatabaseSecret("database")
        assertEquals(32, secret.size)
        assertArrayEquals(secret, CredentialVault(context).loadOrCreateDatabaseSecret("database"))
        assertTrue(record("database").isFile)
        assertFalse(File(secure, "database.new").exists())

        // Losing the Keystore key while only a .new artifact exists must still fail closed.
        vault.remove("existing")
        vault.remove("database")
        val second = AtomicFile(record("second_db")).startWrite()
        second.write(byteArrayOf(1, 12, 0))
        second.close()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        failure(AppFailure.KeyUnavailable) { CredentialVault(context).loadOrCreateDatabaseSecret("second_db") }
    }

    @Test fun competingInstancesAgreeOnDatabaseSecretAndWriteCompleteRecords() {
        val executor = Executors.newFixedThreadPool(6)
        try {
            val secrets = executor.invokeAll((1..18).map {
                Callable { CredentialVault(context).loadOrCreateDatabaseSecret("database") }
            }).map { it.get(15, TimeUnit.SECONDS) }
            secrets.forEach { assertArrayEquals(secrets.first(), it) }
            executor.invokeAll((1..18).map { value ->
                Callable { CredentialVault(context).seal("shared", ByteArray(4096) { value.toByte() }) }
            }).forEach { it.get(15, TimeUnit.SECONDS) }
            val result = vault.open("shared")
            assertEquals(4096, result.size)
            assertTrue(result.all { it == result.first() })
            assertArrayEquals(secrets.first(), vault.open("database"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun failedReplacementKeepsCommittedRecord() {
        vault.seal("record", byteArrayOf(1, 2, 3))
        val blocked = File(secure, "record.new")
        assertTrue(blocked.mkdir())
        File(blocked, "blocker").writeBytes(byteArrayOf(1))
        try {
            failure(AppFailure.Storage) { vault.seal("record", byteArrayOf(9)) }
        } finally {
            blocked.deleteRecursively()
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), vault.open("record"))
    }

    @Test fun wrappedIdentityRemainsUsableWithoutAnyOriginalP12() {
        val bytes = TestCertificates.p12("client" to TestCertificates.leaf())
        val identity = Pkcs12Importer().importSelected(bytes.inputStream(), "fixture-password".toCharArray(), "client")
        bytes.fill(0)
        val encoded = identity.encode()
        vault.seal("identity", encoded)
        encoded.fill(0)
        val restored = vault.open("identity")
        try {
            val decoded = TlsIdentity.decode(restored)
            assertEquals(identity.certificateChain, decoded.certificateChain)
            assertTrue(decoded.keyManagers().isNotEmpty())
            assertFalse(record("identity").readBytes().toString(Charsets.ISO_8859_1)
                .contains(identity.privateKey.encoded.toString(Charsets.ISO_8859_1)))
        } finally {
            restored.fill(0)
        }
    }

    @Test fun wrappingKeyIsNonExportableAes256WithRandomizedEncryption() {
        vault.seal("record", byteArrayOf(1))
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as javax.crypto.SecretKey
        assertNull(key.encoded)
        assertEquals("AES", key.algorithm)
        val info = javax.crypto.SecretKeyFactory.getInstance("AES", "AndroidKeyStore")
            .getKeySpec(key, android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
        assertEquals(256, info.keySize)
        assertEquals(listOf("GCM"), info.blockModes.toList())
        assertThrows(java.security.InvalidAlgorithmParameterException::class.java) {
            javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").init(
                javax.crypto.Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, ByteArray(12)),
            )
        }
    }

    @Test fun malformedEnvelopeAndMissingRecordFailClosed() {
        failure(AppFailure.KeyUnavailable) { vault.open("missing") }
        vault.seal("record", byteArrayOf(1))
        val original = record("record").readBytes()
        listOf(byteArrayOf(), original.copyOf(5), original + byteArrayOf(0), original.copyOf().apply { this[0] = 99 }).forEach {
            record("record").writeBytes(it)
            failure(AppFailure.KeyUnavailable) { vault.open("record") }
        }
    }

    private fun record(name: String) = File(secure, name)

    private fun failure(expected: AppFailure, block: () -> Any) {
        val error = assertThrows(AppFailureException::class.java) { block() }
        assertEquals(expected, error.failure)
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
        assertFalse(error.stackTraceToString().contains(root.path))
        assertFalse(error.stackTraceToString().contains("unit-test-api-key"))
    }
}
