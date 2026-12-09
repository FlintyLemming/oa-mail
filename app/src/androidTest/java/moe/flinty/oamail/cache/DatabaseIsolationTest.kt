package moe.flinty.oamail.cache

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.state.CachePolicyEntity
import moe.flinty.oamail.state.DEFAULT_CACHE_LIMIT_BYTES
import moe.flinty.oamail.state.ImagePermissionEntity
import moe.flinty.oamail.state.OperationCounterEntity
import moe.flinty.oamail.state.ReadRecordEntity
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseIsolationTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private val keyAliases = mutableListOf<String>()
    private val tempRoots = mutableListOf<File>()

    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val isolated = createIsolatedContext("dbiso")
        context = isolated.first
        root = isolated.second
        vault = CredentialVault(context)
        factory = DatabaseFactory(context, vault)
    }

    @After
    fun tearDown() {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyAliases.forEach { alias ->
            runCatching {
                if (store.containsAlias(alias)) store.deleteEntry(alias)
            }
        }
        tempRoots.forEach { dir ->
            dir.deleteRecursively()
        }
    }

    @Test
    fun databaseIsNotReadableAsPlainSqlite() {
        val database = factory.openUserState(identity)
        try {
            database.openHelper.writableDatabase.execSQL(
                "INSERT INTO image_permission(sender) VALUES (?)",
                arrayOf("private@example.test"),
            )
        } finally {
            database.close()
        }

        val file = factory.userStateFile(identity)
        assertTrue(file.isFile)
        assertFalse(
            file.readBytes().take(16).toByteArray()
                .contentEquals(SQLITE_HEADER),
        )

        val cacheDb = factory.openMailCacheUnchecked(identity)
        try {
            cacheDb.openHelper.writableDatabase.execSQL(
                "INSERT INTO source(id, name, updatedAtMillis) VALUES (?, ?, ?)",
                arrayOf<Any>("s1", "Private Inbox", 1_700_000_000_000L),
            )
        } finally {
            cacheDb.close()
        }

        val cacheFile = factory.mailCacheFile(identity)
        assertTrue(cacheFile.isFile)
        assertFalse(
            cacheFile.readBytes().take(16).toByteArray()
                .contentEquals(SQLITE_HEADER),
        )
    }

    @Test
    fun openingEncryptedDatabasesWithoutKeyFailsWithoutModifyingFiles() {
        runBlocking {
        factory.openUserState(identity).also { db ->
            try {
                db.imagePermissionDao().insert(ImagePermissionEntity("keyless-check@example.test"))
            } finally {
                db.close()
            }
        }
        factory.openMailCacheUnchecked(identity).also { db ->
            try {
                db.sourceDao().upsertAll(listOf(SourceEntity("src-1", "Main Archive", 100L)))
            } finally {
                db.close()
            }
        }

        val userFile = factory.userStateFile(identity)
        val cacheFile = factory.mailCacheFile(identity)
        val userBytesBefore = userFile.readBytes()
        val cacheBytesBefore = cacheFile.readBytes()

        // Pass a non-destructive error handler because Android's system DefaultDatabaseErrorHandler
        // deletes files when plain SQLite rejects an encrypted SQLCipher header.
        val noDeleteHandler = DatabaseErrorHandler { }
        assertThrows(SQLiteException::class.java) {
            SQLiteDatabase.openDatabase(
                userFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
                noDeleteHandler,
            ).use { plain ->
                plain.rawQuery("SELECT count(*) FROM sqlite_master", null).use { it.moveToFirst() }
            }
        }
        assertThrows(SQLiteException::class.java) {
            SQLiteDatabase.openDatabase(
                cacheFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
                noDeleteHandler,
            ).use { plain ->
                plain.rawQuery("SELECT count(*) FROM sqlite_master", null).use { it.moveToFirst() }
            }
        }

        assertArrayEquals(userBytesBefore, userFile.readBytes())
        assertArrayEquals(cacheBytesBefore, cacheFile.readBytes())

        factory.openUserState(identity).also { db ->
            try {
                assertEquals(listOf("keyless-check@example.test"), db.imagePermissionDao().getAll())
            } finally {
                db.close()
            }
        }
        factory.openMailCacheUnchecked(identity).also { db ->
            try {
                assertEquals(listOf("src-1"), db.sourceDao().getAll().map { it.id })
            } finally {
                db.close()
            }
        }
        }
    }

    @Test
    fun wrongKeyFailsWithoutDestructiveMigrationAndCorrectKeyReopensIntact() {
        runBlocking {
        factory.openUserState(identity).also { db ->
            try {
                db.imagePermissionDao().insert(ImagePermissionEntity("keep-me@example.test"))
                db.readRecordDao().upsert(ReadRecordEntity("mail-42", 7L))
            } finally {
                db.close()
            }
        }
        factory.openMailCacheUnchecked(identity).also { db ->
            try {
                db.mailDao().upsert(sampleMail("mail-42", "Sensitive Subject"))
            } finally {
                db.close()
            }
        }

        val userFile = factory.userStateFile(identity)
        val cacheFile = factory.mailCacheFile(identity)
        val userBytesBefore = userFile.readBytes()
        val cacheBytesBefore = cacheFile.readBytes()

        val (wrongVaultContext, _) = createIsolatedContext("wrongkey")
        val wrongFactory = DatabaseFactory(context, CredentialVault(wrongVaultContext))

        val userError = assertThrows(AppFailureException::class.java) {
            wrongFactory.openUserState(identity)
        }
        assertEquals(AppFailure.KeyUnavailable, userError.failure)
        assertNull(userError.cause)

        val cacheError = assertThrows(AppFailureException::class.java) {
            wrongFactory.openMailCacheUnchecked(identity)
        }
        assertEquals(AppFailure.KeyUnavailable, cacheError.failure)
        assertNull(cacheError.cause)

        assertArrayEquals(userBytesBefore, userFile.readBytes())
        assertArrayEquals(cacheBytesBefore, cacheFile.readBytes())

        factory.openUserState(identity).also { db ->
            try {
                assertEquals(listOf("keep-me@example.test"), db.imagePermissionDao().getAll())
                assertEquals(7L, db.readRecordDao().findByMailId("mail-42")?.version)
            } finally {
                db.close()
            }
        }
        factory.openMailCacheUnchecked(identity).also { db ->
            try {
                assertEquals("Sensitive Subject", db.mailDao().findById("mail-42")?.subject)
            } finally {
                db.close()
            }
        }
        }
    }

    @Test
    fun userStateAndMailCacheUseIndependentSecrets() {
        factory.openUserState(identity).close()
        factory.openMailCacheUnchecked(identity).close()

        val userSecret = vault.loadOrCreateDatabaseSecret(DatabaseFactory.userStateSecretName(identity))
        val cacheSecret = vault.loadOrCreateDatabaseSecret(DatabaseFactory.mailCacheSecretName(identity))
        try {
            assertEquals(32, userSecret.size)
            assertEquals(32, cacheSecret.size)
            assertFalse(userSecret.contentEquals(cacheSecret))
        } finally {
            userSecret.fill(0)
            cacheSecret.fill(0)
        }
    }

    @Test
    fun rawDatabaseWalAndJournalFilesContainNoSensitivePlaintextAndUseWalMemoryTempStore() {
        runBlocking {
        val sensitiveMarkers = listOf(
            "secret-sender-xyz-991@example.test",
            "read-record-unique-mail-7731",
            "Confidential Quarterly Merger Plan 8842",
            "confidential-folded-search-token-6655",
            "secret-attachment-board-deck-5511.pdf",
        )

        val userDb = factory.openUserState(identity)
        val cacheDb = factory.openMailCacheUnchecked(identity)
        try {
            assertEquals("wal", queryStringPragma(userDb.openHelper.writableDatabase, "PRAGMA journal_mode"))
            assertEquals("wal", queryStringPragma(cacheDb.openHelper.writableDatabase, "PRAGMA journal_mode"))
            assertEquals(2L, queryLongPragma(userDb.openHelper.writableDatabase, "PRAGMA temp_store"))
            assertEquals(2L, queryLongPragma(cacheDb.openHelper.writableDatabase, "PRAGMA temp_store"))

            userDb.imagePermissionDao().insert(ImagePermissionEntity(sensitiveMarkers[0]))
            userDb.readRecordDao().upsert(ReadRecordEntity(sensitiveMarkers[1], 1L))
            cacheDb.mailDao().upsert(
                sampleMail(
                    id = sensitiveMarkers[1],
                    subject = sensitiveMarkers[2],
                    searchText = sensitiveMarkers[3],
                    searchFolded = sensitiveMarkers[3].lowercase(),
                ),
            )
            cacheDb.attachmentDao().upsertAll(
                listOf(
                    AttachmentEntity(
                        id = "att-1",
                        mailId = sensitiveMarkers[1],
                        remoteAttachmentId = "rem-1",
                        partId = null,
                        filename = sensitiveMarkers[4],
                        mimeType = "application/pdf",
                        sizeBytes = 4096L,
                        storagePath = "opaque/path/1",
                        objectId = null,
                        embedded = false,
                        sha256 = null,
                    ),
                ),
            )

            // Verify WAL is actively populated while open and contains zero plaintext.
            val userWal = File(factory.userStateFile(identity).path + "-wal")
            val cacheWal = File(factory.mailCacheFile(identity).path + "-wal")
            assertTrue("Expected user-state WAL to exist while open", userWal.isFile && userWal.length() > 0L)
            assertTrue("Expected mail-cache WAL to exist while open", cacheWal.isFile && cacheWal.length() > 0L)
            assertNoPlaintextInDirectory(factory.userStateDir(identity), sensitiveMarkers)
            assertNoPlaintextInDirectory(factory.mailCacheDir(identity), sensitiveMarkers)
        } finally {
            userDb.close()
            cacheDb.close()
        }

        // Verify post-close checkpointed files also contain zero plaintext.
        assertNoPlaintextInDirectory(factory.userStateDir(identity), sensitiveMarkers)
        assertNoPlaintextInDirectory(factory.mailCacheDir(identity), sensitiveMarkers)
        }
    }

    @Test
    fun deletingMailCacheDoesNotAffectUserState() {
        runBlocking {
        factory.openUserState(identity).also { db ->
            try {
                db.imagePermissionDao().insert(ImagePermissionEntity("trusted@example.test"))
                db.readRecordDao().upsert(ReadRecordEntity("m-100", 5L))
                db.operationCounterDao().upsert(OperationCounterEntity(id = 1, value = 5L))
                db.cachePolicyDao().upsert(CachePolicyEntity(id = 1, limitBytes = 256L * 1_048_576L, cacheGeneration = 3L))
            } finally {
                db.close()
            }
        }
        factory.openMailCacheUnchecked(identity).also { db ->
            try {
                db.sourceDao().upsertAll(listOf(SourceEntity("s1", "Archive", 1L)))
                db.mailDao().upsert(sampleMail("m-100", "Disposable Subject"))
                db.mailSourceDao().upsertAll(listOf(MailSourceEntity("m-100", "s1")))
                db.cacheObjectDao().upsert(
                    CacheObjectEntity(
                        objectId = "obj-1",
                        mailId = "m-100",
                        kind = CacheObjectKind.MIME,
                        relativeId = "objects/obj-1",
                        plaintextLength = 100L,
                        physicalBytes = 4096L,
                        committed = true,
                        generation = 3L,
                    ),
                )
                db.bodyManifestDao().upsert(
                    BodyManifestEntity(
                        mailId = "m-100",
                        mimeObjectId = "obj-1",
                        htmlObjectId = null,
                        textObjectId = null,
                        cidMapJson = "{}",
                        attachmentsJson = "[]",
                        generation = 3L,
                        committedAtMillis = 123L,
                    ),
                )
            } finally {
                db.close()
            }
        }

        val mailCacheDir = factory.mailCacheDir(identity)
        assertTrue(mailCacheDir.deleteRecursively())
        assertFalse(mailCacheDir.exists())

        // User state must remain completely intact.
        factory.openUserState(identity).also { db ->
            try {
                assertEquals(listOf("trusted@example.test"), db.imagePermissionDao().getAll())
                assertEquals(5L, db.readRecordDao().findByMailId("m-100")?.version)
                assertEquals(5L, db.operationCounterDao().getCurrent())
                val policy = db.cachePolicyDao().get()
                assertNotNull(policy)
                assertEquals(256L * 1_048_576L, policy!!.limitBytes)
                assertEquals(3L, policy.cacheGeneration)
            } finally {
                db.close()
            }
        }

        // Mail cache can be cleanly recreated without affecting user state.
        factory.openMailCacheUnchecked(identity).also { db ->
            try {
                assertNull(db.mailDao().findById("m-100"))
                assertTrue(db.sourceDao().getAll().isEmpty())
            } finally {
                db.close()
            }
        }
        }
    }

    @Test
    fun mailCacheProductionOpenUsesBudgetAdmissionHook() {
        runBlocking {
        val rejectingAdmission = object : CacheDatabaseOpenAdmission {
            override suspend fun <T> withOpenBudget(
                identity: IdentityKey,
                file: File,
                existsBeforeOpen: Boolean,
                open: () -> T,
            ): T {
                assertFalse(existsBeforeOpen)
                throw AppFailureException(AppFailure.Limit)
            }
        }

        val denied = try {
            factory.openMailCache(identity, rejectingAdmission)
            null
        } catch (failure: AppFailureException) {
            failure
        }
        assertNotNull(denied)
        assertEquals(AppFailure.Limit, denied!!.failure)
        assertFalse(factory.mailCacheFile(identity).exists())

        val seenExists = mutableListOf<Boolean>()
        val admitting = object : CacheDatabaseOpenAdmission {
            override suspend fun <T> withOpenBudget(
                identity: IdentityKey,
                file: File,
                existsBeforeOpen: Boolean,
                open: () -> T,
            ): T {
                seenExists += existsBeforeOpen
                return open()
            }
        }

        factory.openMailCache(identity, admitting).useClose { db ->
            db.sourceDao().upsertAll(listOf(SourceEntity("s-admitted", "Admitted", 1L)))
        }
        factory.openMailCache(identity, admitting).useClose { db ->
            assertEquals(listOf("s-admitted"), db.sourceDao().getAll().map { it.id })
        }
        assertEquals(listOf(false, true), seenExists)
        }
    }

    @Test
    fun defaultCachePolicyIsSeededWith512MiBAndGenerationOne() {
        runBlocking {
        factory.openUserState(identity).also { db ->
            try {
                val policy = db.cachePolicyDao().get()
                assertNotNull(policy)
                assertEquals(1, policy!!.id)
                assertEquals(DEFAULT_CACHE_LIMIT_BYTES, policy.limitBytes)
                assertEquals(536_870_912L, policy.limitBytes)
                assertEquals(1L, policy.cacheGeneration)
                assertEquals(0L, db.operationCounterDao().getCurrent())
            } finally {
                db.close()
            }
        }
        }
    }

    @Test
    fun concurrentWalReadAndWriteWorksWhileOpenAndReopensCleanly() {
        runBlocking {
        val db = factory.openMailCacheUnchecked(identity)
        try {
            db.mailDao().upsert(sampleMail("seed", "Seed Subject"))
            val tasks = (1..8).map { index ->
                async(Dispatchers.IO) {
                    db.mailDao().upsert(sampleMail("mail-$index", "Subject $index"))
                    assertNotNull(db.mailDao().findById("seed"))
                }
            }
            tasks.awaitAll()
            assertEquals(9, db.mailDao().count())
        } finally {
            db.close()
        }

        factory.openMailCacheUnchecked(identity).also { reopened ->
            try {
                assertEquals(9, reopened.mailDao().count())
            } finally {
                reopened.close()
            }
        }
        }
    }

    private fun createIsolatedContext(prefix: String): Pair<Context, File> {
        val id = "$prefix-${UUID.randomUUID()}"
        val dir = File(baseContext.noBackupFilesDir, id)
        tempRoots += dir
        val wrapped = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = dir
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAliases += "${wrapped.packageName}.credentials.v1"
        return wrapped to dir
    }

    private fun sampleMail(
        id: String,
        subject: String,
        searchText: String = subject,
        searchFolded: String = subject.lowercase(),
    ) = MailEntity(
        id = id,
        sourceId = "s1",
        sentAtMillis = 1_700_000_000_000L,
        archivedAtMillis = 1_700_000_001_000L,
        subject = subject,
        senderAddress = "sender@example.test",
        senderName = "Sender",
        recipientsJson = "[\"reader@example.test\"]",
        attachmentPresence = AttachmentPresence.UNKNOWN,
        sizeBytes = 1024L,
        storagePath = "storage/$id",
        completeness = "LIST",
        bodyState = CacheBodyState.METADATA_ONLY,
        searchText = searchText,
        searchFolded = searchFolded,
        lastAccessMillis = 1_700_000_002_000L,
        openedByUser = false,
        prefetchedAtMillis = null,
    )

    private fun assertNoPlaintextInDirectory(directory: File, markers: List<String>) {
        val files = directory.walkTopDown().filter { it.isFile }.toList()
        assertTrue("Expected encrypted files under $directory", files.isNotEmpty())
        files.forEach { file ->
            val raw = file.readBytes()
            val latin1 = raw.toString(Charsets.ISO_8859_1)
            val utf8 = raw.toString(Charsets.UTF_8)
            markers.forEach { marker ->
                assertFalse("Plaintext '$marker' leaked into ${file.name}", latin1.contains(marker))
                assertFalse("Plaintext '$marker' leaked into ${file.name}", utf8.contains(marker))
            }
        }
    }

    private fun queryStringPragma(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String): String =
        db.query(sql).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getString(0).lowercase()
        }

    private fun queryLongPragma(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String): Long =
        db.query(sql).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getLong(0)
        }

    private inline fun <T> MailCacheDatabase.useClose(block: (MailCacheDatabase) -> T): T = try {
        block(this)
    } finally {
        close()
    }

    private companion object {
        val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    }
}
