package moe.flinty.oamail.cache

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.annotation.VisibleForTesting
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.state.DEFAULT_CACHE_LIMIT_BYTES
import moe.flinty.oamail.state.UserStateDatabase
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * Budget admission gate for creating, migrating, or reopening [MailCacheDatabase].
 * Production callers must route mail-cache database opens through the budget coordinator
 * so initial creation, schema migrations, and checkpoints are metered against cache limits.
 */
interface CacheDatabaseOpenAdmission {
    suspend fun <T> withOpenBudget(
        identity: IdentityKey,
        file: File,
        existsBeforeOpen: Boolean,
        open: () -> T,
    ): T
}

class DatabaseFactory(
    private val context: Context,
    private val vault: CredentialVault,
) {
    /** Storage-layer and test path locator; never expose to WebView or UI. */
    fun userStateDir(identity: IdentityKey): File = userStateDir(context.noBackupFilesDir, identity)

    /** Storage-layer and test file locator; never expose to WebView or UI. */
    fun userStateFile(identity: IdentityKey): File = userStateFile(context.noBackupFilesDir, identity)

    /** Storage-layer and test path locator for the metered mail-cache root; never expose to WebView or UI. */
    fun mailCacheDir(identity: IdentityKey): File = mailCacheDir(context.noBackupFilesDir, identity)

    /** Storage-layer and test file locator; never expose to WebView or UI. */
    fun mailCacheFile(identity: IdentityKey): File = mailCacheFile(context.noBackupFilesDir, identity)

    fun openUserState(identity: IdentityKey): UserStateDatabase = openEncryptedDatabase(
        dbClass = UserStateDatabase::class.java,
        file = userStateFile(identity),
        secretName = userStateSecretName(identity),
        callback = userStateSeedCallback,
        migrations = arrayOf(UserStateDatabase.MIGRATION_1_2, UserStateDatabase.MIGRATION_2_3),
    )

    /**
     * Production mail-cache open entry point gated by [CacheDatabaseOpenAdmission].
     */
    suspend fun openMailCache(
        identity: IdentityKey,
        admission: CacheDatabaseOpenAdmission,
    ): MailCacheDatabase {
        val file = mailCacheFile(identity)
        val existsBeforeOpen = file.exists()
        return admission.withOpenBudget(identity, file, existsBeforeOpen) {
            openMailCacheInternal(identity, file)
        }
    }

    /**
     * Direct mail-cache open without budget admission.
     * Restricted to storage internals (invoked inside budget admission) and storage isolation tests.
     */
    @VisibleForTesting
    fun openMailCacheUnchecked(identity: IdentityKey): MailCacheDatabase =
        openMailCacheInternal(identity, mailCacheFile(identity))

    private fun openMailCacheInternal(identity: IdentityKey, file: File): MailCacheDatabase =
        openEncryptedDatabase(
            dbClass = MailCacheDatabase::class.java,
            file = file,
            secretName = mailCacheSecretName(identity),
            callback = null,
            migrations = emptyArray(),
        )

    private fun <T : RoomDatabase> openEncryptedDatabase(
        dbClass: Class<T>,
        file: File,
        secretName: String,
        callback: RoomDatabase.Callback?,
        migrations: Array<Migration>,
    ): T {
        ensureSqlCipherLoaded()
        ensureParentDirectory(file)

        val rawSecret = vault.loadOrCreateDatabaseSecret(secretName)
        val keyMaterial = try {
            if (rawSecret.size != DATABASE_SECRET_BYTES) {
                throw AppFailureException(AppFailure.KeyUnavailable)
            }
            rawSecret.copyOf()
        } finally {
            rawSecret.fill(0)
        }

        val hook = object : SQLiteDatabaseHook {
            override fun preKey(connection: SQLiteConnection) = Unit

            override fun postKey(connection: SQLiteConnection) {
                connection.execute("PRAGMA temp_store = MEMORY;", null, null)
            }
        }

        val openHelperFactory = WipingSupportOpenHelperFactory(
            delegate = SupportOpenHelperFactory(keyMaterial, hook, true),
            keyMaterial = keyMaterial,
        )

        var database: T? = null
        var opened = false
        try {
            val builder = Room.databaseBuilder(context, dbClass, file.absolutePath)
                .openHelperFactory(openHelperFactory)
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            if (migrations.isNotEmpty()) {
                builder.addMigrations(*migrations)
            }
            if (callback != null) {
                builder.addCallback(callback)
            }
            val built = builder.build()
            database = built
            // Eagerly open so keying errors fail closed immediately and never defer decryption failures.
            built.openHelper.writableDatabase
            opened = true
            return built
        } catch (failure: AppFailureException) {
            throw AppFailureException(failure.failure)
        } catch (failure: IllegalStateException) {
            throw failure
        } catch (_: SQLiteDatabaseCorruptException) {
            throw AppFailureException(AppFailure.KeyUnavailable)
        } catch (_: SQLiteFullException) {
            throw AppFailureException(AppFailure.Limit)
        } catch (failure: SQLiteException) {
            if (isDecryptionFailure(failure)) {
                throw AppFailureException(AppFailure.KeyUnavailable)
            }
            throw AppFailureException(AppFailure.Storage)
        } catch (_: Exception) {
            throw AppFailureException(AppFailure.Storage)
        } finally {
            if (!opened) {
                try {
                    database?.close()
                } catch (_: Exception) {
                }
                keyMaterial.fill(0)
            }
        }
    }

    private fun ensureParentDirectory(file: File) {
        if (file.isDirectory) throw AppFailureException(AppFailure.Storage)
        val parent = file.parentFile ?: throw AppFailureException(AppFailure.Storage)
        if (parent.exists() && !parent.isDirectory) throw AppFailureException(AppFailure.Storage)
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw AppFailureException(AppFailure.Storage)
        }
    }

    private fun isDecryptionFailure(failure: SQLiteException): Boolean {
        val message = failure.message ?: return false
        return message.contains("not a database", ignoreCase = true) ||
            message.contains("file is encrypted", ignoreCase = true) ||
            message.contains("hmac", ignoreCase = true) ||
            message.contains("malformed", ignoreCase = true)
    }

    override fun toString(): String = "DatabaseFactory(redacted)"

    private class WipingSupportOpenHelperFactory(
        private val delegate: SupportSQLiteOpenHelper.Factory,
        private val keyMaterial: ByteArray,
    ) : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
            WipingSupportOpenHelper(delegate.create(configuration), keyMaterial)
    }

    private class WipingSupportOpenHelper(
        private val delegate: SupportSQLiteOpenHelper,
        private val keyMaterial: ByteArray,
    ) : SupportSQLiteOpenHelper by delegate {
        override fun close() {
            try {
                delegate.close()
            } finally {
                keyMaterial.fill(0)
            }
        }
    }

    companion object {
        private const val IDENTITY_SERIALIZATION_VERSION: Byte = 1
        private const val DATABASE_SECRET_BYTES = 32
        private const val USER_STATE_DIR_NAME = "user-state"
        private const val MAIL_CACHE_DIR_NAME = "mail-cache"
        private const val USER_STATE_DB_FILENAME = "user_state.db"
        private const val MAIL_CACHE_DB_FILENAME = "mail_cache.db"
        private const val USER_STATE_SECRET_PREFIX = "db_user_state_"
        private const val MAIL_CACHE_SECRET_PREFIX = "db_mail_cache_"
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )

        private val nativeLoadLock = Any()
        @Volatile
        private var sqlCipherLoaded = false

        private val userStateSeedCallback = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "INSERT OR IGNORE INTO cache_policy(id, limitBytes, cacheGeneration) VALUES (1, ?, 1)",
                    arrayOf<Any>(DEFAULT_CACHE_LIMIT_BYTES),
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO operation_counter(id, value) VALUES (1, 0)",
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO preferences(" +
                        "id, prefetchEnabled, prefetchDays, prefetchCount, prefetchMaxMimeMb, " +
                        "prefetchWifiOnly, prefetchIntervalMinutes, themeMode, dynamicColor, " +
                        "readingDensity, revision" +
                        ") VALUES (1, 1, 7, 100, 5, 1, 30, 'SYSTEM', 1, 'COMPACT', 1)",
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO prefetch_result(" +
                        "id, completed, skipped, failed, pauseReason, lastSuccessMillis, " +
                        "notBeforeMillis, consecutiveTransientFailures, authFailedEpoch, updatedAtMillis" +
                        ") VALUES (1, 0, 0, 0, 'NONE', NULL, NULL, 0, NULL, NULL)",
                )
            }
        }

        private fun ensureSqlCipherLoaded() {
            if (sqlCipherLoaded) return
            synchronized(nativeLoadLock) {
                if (!sqlCipherLoaded) {
                    System.loadLibrary("sqlcipher")
                    sqlCipherLoaded = true
                }
            }
        }

        fun canonicalIdentityBytes(identity: IdentityKey): ByteArray {
            val canonicalBase = normalizeApiBase(identity.apiBase).toString()
            require(identity.userId.isNotBlank()) { "Invalid identity userId" }
            val baseBytes = canonicalBase.toByteArray(Charsets.UTF_8)
            val userBytes = identity.userId.toByteArray(Charsets.UTF_8)
            val buffer = ByteBuffer.allocate(1 + 4 + baseBytes.size + 4 + userBytes.size)
                .order(ByteOrder.BIG_ENDIAN)
            buffer.put(IDENTITY_SERIALIZATION_VERSION)
            buffer.putInt(baseBytes.size)
            buffer.put(baseBytes)
            buffer.putInt(userBytes.size)
            buffer.put(userBytes)
            return buffer.array()
        }

        fun identityStorageHash(identity: IdentityKey): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(canonicalIdentityBytes(identity))
            val chars = CharArray(digest.size * 2)
            digest.forEachIndexed { index, byte ->
                val unsigned = byte.toInt() and 0xff
                chars[index * 2] = HEX_CHARS[unsigned ushr 4]
                chars[index * 2 + 1] = HEX_CHARS[unsigned and 0x0f]
            }
            return String(chars)
        }

        fun userStateSecretName(identity: IdentityKey): String =
            USER_STATE_SECRET_PREFIX + identityStorageHash(identity)

        fun mailCacheSecretName(identity: IdentityKey): String =
            MAIL_CACHE_SECRET_PREFIX + identityStorageHash(identity)

        fun userStateDir(noBackupFilesDir: File, identity: IdentityKey): File =
            File(File(noBackupFilesDir, USER_STATE_DIR_NAME), identityStorageHash(identity))

        fun userStateFile(noBackupFilesDir: File, identity: IdentityKey): File =
            File(userStateDir(noBackupFilesDir, identity), USER_STATE_DB_FILENAME)

        fun mailCacheDir(noBackupFilesDir: File, identity: IdentityKey): File =
            File(File(noBackupFilesDir, MAIL_CACHE_DIR_NAME), identityStorageHash(identity))

        fun mailCacheFile(noBackupFilesDir: File, identity: IdentityKey): File =
            File(mailCacheDir(noBackupFilesDir, identity), MAIL_CACHE_DB_FILENAME)
    }
}
