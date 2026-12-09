package moe.flinty.oamail.cache

import java.io.File
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DEFAULT_CACHE_LIMIT_BYTES
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DatabaseFactoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun canonicalIdentityHashIsDeterministicHexWithoutRawIdentity() {
        val identity = IdentityKey("https://archive.example/team/api/v1/", "alice@example.test")
        val hash = DatabaseFactory.identityStorageHash(identity)
        assertTrue("Expected 64 lowercase hex chars, got: $hash", Regex("[0-9a-f]{64}").matches(hash))
        assertEquals(hash, DatabaseFactory.identityStorageHash(identity))
        assertEquals(
            hash,
            DatabaseFactory.identityStorageHash(
                IdentityKey("https://ARCHIVE.EXAMPLE/team/api/v1", "alice@example.test"),
            ),
        )
        assertFalse(hash.contains("archive"))
        assertFalse(hash.contains("alice"))
        assertFalse(hash.contains("example"))
    }

    @Test
    fun canonicalIdentitySerializationSeparatesUsersSubpathsAndBoundaries() {
        val base = IdentityKey("https://archive.example/api/v1/", "user-1")
        val otherUser = IdentityKey("https://archive.example/api/v1/", "user-2")
        val upperUser = IdentityKey("https://archive.example/api/v1/", "USER-1")
        val subpathA = IdentityKey("https://archive.example/one/api/v1/", "user-1")
        val subpathB = IdentityKey("https://archive.example/two/api/v1/", "user-1")
        val boundaryOne = IdentityKey("https://archive.example/a/api/v1/", "b")
        val boundaryTwo = IdentityKey("https://archive.example/api/v1/", "a/b")

        val hashes = setOf(
            DatabaseFactory.identityStorageHash(base),
            DatabaseFactory.identityStorageHash(otherUser),
            DatabaseFactory.identityStorageHash(upperUser),
            DatabaseFactory.identityStorageHash(subpathA),
            DatabaseFactory.identityStorageHash(subpathB),
            DatabaseFactory.identityStorageHash(boundaryOne),
            DatabaseFactory.identityStorageHash(boundaryTwo),
        )
        assertEquals(7, hashes.size)

        assertFalse(
            DatabaseFactory.canonicalIdentityBytes(boundaryOne)
                .contentEquals(DatabaseFactory.canonicalIdentityBytes(boundaryTwo)),
        )
        assertArrayEquals(
            DatabaseFactory.canonicalIdentityBytes(base),
            DatabaseFactory.canonicalIdentityBytes(
                IdentityKey("https://archive.example/api/v1/", "user-1"),
            ),
        )
    }

    @Test
    fun invalidIdentityKeysAreRejectedBeforePathOrSecretDerivation() {
        val invalid = listOf(
            IdentityKey("http://archive.example/api/v1/", "u1"),
            IdentityKey("https://user:pass@archive.example/api/v1/", "u1"),
            IdentityKey("https://archive.example/api/v1/", ""),
            IdentityKey("https://archive.example/api/v1/", "   "),
            IdentityKey("", "u1"),
        )
        invalid.forEach { identity ->
            assertThrows(IllegalArgumentException::class.java) {
                DatabaseFactory.identityStorageHash(identity)
            }
        }
    }

    @Test
    fun storagePathsSeparateUserStateFromMailCacheAndExcludeSensitiveStrings() {
        val root = tempFolder.newFolder("no_backup")
        val identity = IdentityKey("https://mail.corp.example/sub/api/v1/", "secret.user@corp.example")
        val hash = DatabaseFactory.identityStorageHash(identity)

        val userStateDir = DatabaseFactory.userStateDir(root, identity)
        val userStateFile = DatabaseFactory.userStateFile(root, identity)
        val mailCacheDir = DatabaseFactory.mailCacheDir(root, identity)
        val mailCacheFile = DatabaseFactory.mailCacheFile(root, identity)

        assertEquals(File(File(root, "user-state"), hash), userStateDir)
        assertEquals(File(File(root, "mail-cache"), hash), mailCacheDir)
        assertEquals(userStateDir, userStateFile.parentFile)
        assertEquals(mailCacheDir, mailCacheFile.parentFile)
        assertNotEquals(userStateDir, mailCacheDir)
        assertNotEquals(userStateFile, mailCacheFile)

        listOf(userStateDir, userStateFile, mailCacheDir, mailCacheFile).forEach { file ->
            val relative = file.relativeTo(root).path
            assertFalse("Path leaked host: $relative", relative.contains("corp.example"))
            assertFalse("Path leaked user: $relative", relative.contains("secret.user"))
            assertFalse("Path leaked subpath: $relative", relative.contains("/sub/"))
        }
    }

    @Test
    fun databaseSecretNamesAreDistinctValidVaultRecordsWithoutRawIdentity() {
        val vaultRecordRegex = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val identityA = IdentityKey("https://archive.example/api/v1/", "alice@example.test")
        val identityB = IdentityKey("https://archive.example/api/v1/", "bob@example.test")

        val userStateA = DatabaseFactory.userStateSecretName(identityA)
        val mailCacheA = DatabaseFactory.mailCacheSecretName(identityA)
        val userStateB = DatabaseFactory.userStateSecretName(identityB)
        val mailCacheB = DatabaseFactory.mailCacheSecretName(identityB)

        val names = setOf(userStateA, mailCacheA, userStateB, mailCacheB)
        assertEquals(4, names.size)
        names.forEach { name ->
            assertTrue("Invalid vault record name: $name", vaultRecordRegex.matches(name))
            assertFalse(name.contains("archive.example"))
            assertFalse(name.contains("alice"))
            assertFalse(name.contains("bob"))
            assertFalse(name.startsWith("conn_"))
        }
    }

    @Test
    fun sharedEnumsAndCachePolicyDefaultsMatchSpecification() {
        assertEquals(listOf("READ", "UNREAD", "UNKNOWN"), ReadStatus.entries.map { it.name })
        assertEquals(listOf("YES", "NO", "UNKNOWN"), AttachmentPresence.entries.map { it.name })
        assertEquals(listOf("METADATA_ONLY", "STAGING", "READY"), CacheBodyState.entries.map { it.name })
        assertEquals(
            listOf("MIME", "HTML", "TEXT", "CID", "ATTACHMENT", "SHARE", "TEMP"),
            CacheObjectKind.entries.map { it.name },
        )
        assertEquals(536_870_912L, DEFAULT_CACHE_LIMIT_BYTES)
        val policy = CachePolicyEntity()
        assertEquals(1, policy.id)
        assertEquals(536_870_912L, policy.limitBytes)
        assertEquals(1L, policy.cacheGeneration)
    }
}
