package moe.flinty.oamail.state

import android.content.Context
import android.content.ContextWrapper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.CacheCommitter
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.DefaultCacheMaintenance
import moe.flinty.oamail.cache.DefaultCacheManager
import moe.flinty.oamail.cache.EncryptedObjectStore
import moe.flinty.oamail.cache.LimitChangeResult
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.cache.StagedBody
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.FetchPriority
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsMigrationTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var sessionRuntime: SessionRuntime
    private lateinit var keyAlias: String
    private val openDbs = mutableListOf<UserStateDatabase>()
    private val openManagers = mutableListOf<DefaultCacheManager>()

    private val identity = IdentityKey("https://archive.example/api/v1/", "mig-user")

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val id = "settings-mig-${UUID.randomUUID()}"
        root = File(baseContext.noBackupFilesDir, id)
        context = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = root
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAlias = "${context.packageName}.credentials.v1"
        vault = CredentialVault(context)
        factory = DatabaseFactory(context, vault)
        sessionRuntime = SessionRuntime()
    }

    @After
    fun tearDown() {
        runBlocking {
            openManagers.forEach { runCatching { it.close() } }
            openManagers.clear()
        }
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        runCatching {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        }
        root.deleteRecursively()
    }

    @Test
    fun v1ToV2MigrationPreservesAllUserStateRowsAndPersistsSettingsAcrossReopen() = runBlocking {
        val customLimit = 256L * MIB
        val customGeneration = 7L

        // 1. Create a real SQLCipher v1 UserStateDatabase matching 1.json exactly.
        createRealEncryptedV1Database(
            identity = identity,
            senderPermission = "trusted@example.test",
            readMailId = "mail-v1-read",
            readVersion = 42L,
            operationCounter = 42L,
            limitBytes = customLimit,
            cacheGeneration = customGeneration,
        )

        // 2. Open through production DatabaseFactory (executes MIGRATION_1_2 on encrypted SQLCipher DB).
        val migratedDb = factory.openUserState(identity).also { openDbs += it }
        assertEquals(listOf("trusted@example.test"), migratedDb.imagePermissionDao().getAll())
        assertEquals(42L, migratedDb.readRecordDao().findByMailId("mail-v1-read")?.version)
        assertEquals(42L, migratedDb.operationCounterDao().getCurrent())
        val cachePolicy = migratedDb.cachePolicyDao().get()!!
        assertEquals(customLimit, cachePolicy.limitBytes)
        assertEquals(customGeneration, cachePolicy.cacheGeneration)

        val settingsRepo = DefaultSettingsRepository(identity, migratedDb)
        val initial = settingsRepo.observe().first()
        assertEquals(PrefetchPolicy(), initial.prefetch)
        assertEquals(Appearance(), initial.appearance)
        assertEquals(customLimit, initial.cacheLimitBytes)
        assertEquals(1L, initial.revision)

        val initialResult = migratedDb.prefetchResultDao().get()!!
        assertEquals(0, initialResult.completed)
        assertEquals(0, initialResult.skipped)
        assertEquals(0, initialResult.failed)
        assertEquals("NONE", initialResult.pauseReason)
        assertNull(initialResult.lastSuccessMillis)
        assertNull(initialResult.notBeforeMillis)

        // 3. Update settings and verify validation against cache_policy.limitBytes and revision bump.
        val updatedPrefetch = PrefetchPolicy(
            enabled = true,
            days = 14,
            count = 250,
            maxMimeMb = 10,
            wifiOnly = false,
            intervalMinutes = 45L,
        )
        val updatedAppearance = Appearance(
            theme = ThemeMode.DARK,
            dynamicColor = false,
            density = ReadingDensity.COMFORTABLE,
        )
        settingsRepo.updatePrefetch(updatedPrefetch)
        settingsRepo.updateAppearance(updatedAppearance)

        // Invalid policy exceeding 80% of customLimit (256 MiB -> 204.8 MiB) must be rejected atomically.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                settingsRepo.updatePrefetch(updatedPrefetch.copy(maxMimeMb = 205))
            }
        }

        val afterUpdate = settingsRepo.observe().first()
        assertEquals(updatedPrefetch, afterUpdate.prefetch)
        assertEquals(updatedAppearance, afterUpdate.appearance)
        assertEquals(customLimit, afterUpdate.cacheLimitBytes)
        assertEquals(2L, afterUpdate.revision)

        // 4. Close and reopen: migrated user state + updated settings must all survive reopen intact.
        migratedDb.close()
        openDbs.remove(migratedDb)

        // Raw database file must still be encrypted (no SQLite header, no plaintext strings).
        val rawBytes = factory.userStateFile(identity).readBytes()
        assertFalse(rawBytes.take(16).toByteArray().contentEquals("SQLite format 3\u0000".toByteArray()))
        assertFalse(String(rawBytes, Charsets.ISO_8859_1).contains("trusted@example.test"))

        val reopenedDb = factory.openUserState(identity).also { openDbs += it }
        val reopenedSettings = DefaultSettingsRepository(identity, reopenedDb).observe().first()
        assertEquals(updatedPrefetch, reopenedSettings.prefetch)
        assertEquals(updatedAppearance, reopenedSettings.appearance)
        assertEquals(customLimit, reopenedSettings.cacheLimitBytes)
        assertEquals(2L, reopenedSettings.revision)
        assertEquals(listOf("trusted@example.test"), reopenedDb.imagePermissionDao().getAll())
        assertEquals(42L, reopenedDb.readRecordDao().findByMailId("mail-v1-read")?.version)
        assertEquals(42L, reopenedDb.operationCounterDao().getCurrent())
        assertEquals(customGeneration, reopenedDb.cachePolicyDao().get()!!.cacheGeneration)
    }

    @Test
    fun prefetchLimitConflictPreservesMaxMimeMbAndReducingDaysOrCountKeepsOpenedCache() = runBlocking {
        val stamp = sessionRuntime.activate(identity)
        val db = factory.openUserState(identity).also { openDbs += it }
        val settingsRepo = DefaultSettingsRepository(identity, db)
        val manager = DefaultCacheManager(identity, sessionRuntime, db, factory).also { openManagers += it }
        val store = EncryptedObjectStore(identity, vault, manager)
        val committer = CacheCommitter(identity, manager, store)
        val maintenance = DefaultCacheMaintenance(identity, db, manager, store)

        // Seed an opened mail inside cache.
        val ticket = manager.ticket(stamp, FetchPriority.FOREGROUND)
        manager.writeMetadata(ticket, growthPages = 6) { mailDb ->
            mailDb.mailDao().upsert(
                MailEntity(
                    id = "m-opened-keep",
                    sourceId = "s1",
                    sentAtMillis = 1_700_000_000_000L,
                    archivedAtMillis = 1_700_000_001_000L,
                    subject = "Opened Mail",
                    senderAddress = "a@example.test",
                    senderName = "A",
                    recipientsJson = "[]",
                    attachmentPresence = AttachmentPresence.NO,
                    sizeBytes = 1024L,
                    storagePath = "storage/m-opened-keep",
                    completeness = "LIST",
                    bodyState = CacheBodyState.METADATA_ONLY,
                    searchText = "Opened Mail",
                    searchFolded = "opened mail",
                    lastAccessMillis = 1_700_000_002_000L,
                    openedByUser = true,
                    prefetchedAtMillis = null,
                ),
            )
        }
        val mimeId = store.write(ticket, CacheObjectKind.MIME, ByteArrayInputStream(ByteArray(16 * 1024) { 0x33 }))
        committer.commit(
            ticket,
            StagedBody(MailKey(identity, "m-opened-keep"), mimeId, null, null, emptyMap(), emptyList()),
        )

        // Default maxMimeMb = 5 -> reducing cache limit to 6 MiB (80% = 4.8 MiB < 5 MiB) MUST return PREFETCH_LIMIT_CONFLICT.
        val conflictPreview = maintenance.previewLimit(6L * MIB)
        assertTrue(conflictPreview.prefetchLimitConflict)
        assertFalse(conflictPreview.belowMinimumFootprint)
        assertEquals(LimitChangeResult.PREFETCH_LIMIT_CONFLICT, maintenance.applyLimit(conflictPreview, confirmed = true))
        assertEquals(DEFAULT_CACHE_LIMIT_BYTES, db.cachePolicyDao().get()!!.limitBytes)
        assertEquals(5, settingsRepo.observe().first().prefetch.maxMimeMb)
        assertTrue("Cache must NOT be evicted on PREFETCH_LIMIT_CONFLICT", store.objectFile(mimeId).exists())

        // Lowering maxMimeMb to 1 MiB allows reducing cache limit to 2 MiB cleanly.
        settingsRepo.updatePrefetch(PrefetchPolicy(days = 3, count = 20, maxMimeMb = 1))
        // Reducing days/count must NOT delete opened cached mail.
        assertTrue(store.objectFile(mimeId).exists())

        val okPreview = maintenance.previewLimit(2L * MIB)
        assertFalse(okPreview.prefetchLimitConflict)
        assertFalse(okPreview.belowMinimumFootprint)
        assertEquals(LimitChangeResult.APPLIED, maintenance.applyLimit(okPreview, confirmed = true))
        assertEquals(2L * MIB, settingsRepo.observe().first().cacheLimitBytes)
        assertTrue(store.objectFile(mimeId).exists())

        // 1 MiB cannot accommodate minimum single-mail + DB footprint -> rejected cleanly.
        val tooSmallPreview = maintenance.previewLimit(1L * MIB)
        assertTrue(tooSmallPreview.belowMinimumFootprint)
        assertEquals(LimitChangeResult.INSUFFICIENT_SPACE, maintenance.applyLimit(tooSmallPreview, confirmed = true))
        assertEquals(2L * MIB, db.cachePolicyDao().get()!!.limitBytes)
    }

    @Test
    fun wrongKeyOnV1DatabaseFailsClosedWithoutDestructiveMigration() {
        createRealEncryptedV1Database(
            identity = identity,
            senderPermission = "secret@example.test",
            readMailId = "m1",
            readVersion = 1L,
            operationCounter = 1L,
            limitBytes = DEFAULT_CACHE_LIMIT_BYTES,
            cacheGeneration = 1L,
        )
        // Corrupt the stored vault secret so decryption fails.
        val secretName = DatabaseFactory.userStateSecretName(identity)
        vault.remove(secretName)
        vault.seal(secretName, ByteArray(32) { 0x5A })

        val error = assertThrows(AppFailureException::class.java) {
            factory.openUserState(identity)
        }
        assertEquals(AppFailure.KeyUnavailable, error.failure)
        assertTrue("Encrypted v1 DB file must NOT be wiped on wrong key", factory.userStateFile(identity).isFile)
    }

    private fun createRealEncryptedV1Database(
        identity: IdentityKey,
        senderPermission: String,
        readMailId: String,
        readVersion: Long,
        operationCounter: Long,
        limitBytes: Long,
        cacheGeneration: Long,
    ) {
        System.loadLibrary("sqlcipher")
        val file = factory.userStateFile(identity)
        file.parentFile!!.mkdirs()
        val key = vault.loadOrCreateDatabaseSecret(DatabaseFactory.userStateSecretName(identity))
        try {
            val hook = object : SQLiteDatabaseHook {
                override fun preKey(connection: SQLiteConnection) = Unit
                override fun postKey(connection: SQLiteConnection) {
                    connection.execute("PRAGMA temp_store = MEMORY;", null, null)
                }
            }
            val helperFactory = SupportOpenHelperFactory(key.copyOf(), hook, true)
            val helper = helperFactory.create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(file.absolutePath)
                    .callback(
                        object : SupportSQLiteOpenHelper.Callback(1) {
                            override fun onCreate(db: SupportSQLiteDatabase) {
                                db.execSQL("CREATE TABLE IF NOT EXISTS `image_permission` (`sender` TEXT NOT NULL, PRIMARY KEY(`sender`))")
                                db.execSQL("CREATE TABLE IF NOT EXISTS `read_record` (`mailId` TEXT NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`mailId`))")
                                db.execSQL("CREATE TABLE IF NOT EXISTS `operation_counter` (`id` INTEGER NOT NULL, `value` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                                db.execSQL("CREATE TABLE IF NOT EXISTS `cache_policy` (`id` INTEGER NOT NULL, `limitBytes` INTEGER NOT NULL DEFAULT 536870912, `cacheGeneration` INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(`id`))")
                                db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                                db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'a0c13778921ce320e4c573bc11204210')")
                            }

                            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                        },
                    )
                    .build(),
            )
            helper.use {
                val sqlDb = it.writableDatabase
                sqlDb.execSQL("INSERT INTO `image_permission`(`sender`) VALUES (?)", arrayOf<Any>(senderPermission))
                sqlDb.execSQL("INSERT INTO `read_record`(`mailId`, `version`) VALUES (?, ?)", arrayOf<Any>(readMailId, readVersion))
                sqlDb.execSQL("INSERT INTO `operation_counter`(`id`, `value`) VALUES (1, ?)", arrayOf<Any>(operationCounter))
                sqlDb.execSQL(
                    "INSERT INTO `cache_policy`(`id`, `limitBytes`, `cacheGeneration`) VALUES (1, ?, ?)",
                    arrayOf<Any>(limitBytes, cacheGeneration),
                )
            }
        } finally {
            key.fill(0)
        }
    }
}
