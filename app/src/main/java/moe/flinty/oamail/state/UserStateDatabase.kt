package moe.flinty.oamail.state

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface ImagePermissionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: ImagePermissionEntity)

    @Query("DELETE FROM image_permission WHERE sender = :sender")
    suspend fun delete(sender: String)

    @Query("SELECT sender FROM image_permission ORDER BY sender ASC")
    fun observeAll(): Flow<List<String>>

    @Query("SELECT sender FROM image_permission ORDER BY sender ASC")
    suspend fun getAll(): List<String>
}

@Dao
interface ReadRecordDao {
    @Query("SELECT * FROM read_record WHERE mailId = :mailId")
    suspend fun findByMailId(mailId: String): ReadRecordEntity?

    @Query("SELECT * FROM read_record WHERE mailId IN (:mailIds)")
    suspend fun findByMailIds(mailIds: List<String>): List<ReadRecordEntity>

    @Query("SELECT * FROM read_record WHERE mailId = :mailId")
    fun observeByMailId(mailId: String): Flow<ReadRecordEntity?>

    @Query("SELECT * FROM read_record")
    fun observeAll(): Flow<List<ReadRecordEntity>>

    @Query("SELECT mailId FROM read_record")
    fun observeAllMailIds(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ReadRecordEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ReadRecordEntity>)

    @Query("DELETE FROM read_record WHERE mailId = :mailId")
    suspend fun deleteByMailId(mailId: String): Int

    @Query("DELETE FROM read_record WHERE mailId IN (:mailIds)")
    suspend fun deleteByMailIds(mailIds: List<String>): Int

    @Query("DELETE FROM read_record WHERE mailId = :mailId AND version = :expectedVersion")
    suspend fun deleteIfVersion(mailId: String, expectedVersion: Long): Int

    @Query(
        "UPDATE read_record SET version = :restoredVersion, read = :restoredRead " +
            "WHERE mailId = :mailId AND version = :expectedVersion",
    )
    suspend fun updateIfVersion(
        mailId: String,
        expectedVersion: Long,
        restoredVersion: Long,
        restoredRead: Boolean,
    ): Int
}

@Dao
interface OperationCounterDao {
    @Query("SELECT value FROM operation_counter WHERE id = 1")
    suspend fun getCurrent(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OperationCounterEntity)
}

@Dao
interface CachePolicyDao {
    @Query("SELECT * FROM cache_policy WHERE id = 1")
    suspend fun get(): CachePolicyEntity?

    @Query("SELECT * FROM cache_policy WHERE id = 1")
    fun observe(): Flow<CachePolicyEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CachePolicyEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: CachePolicyEntity)
}

@Dao
interface PreferencesDao {
    @Query("SELECT * FROM preferences WHERE id = 1")
    suspend fun get(): PreferencesEntity?

    @Query("SELECT * FROM preferences WHERE id = 1")
    fun observe(): Flow<PreferencesEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PreferencesEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: PreferencesEntity)
}

@Dao
interface PrefetchResultDao {
    @Query("SELECT * FROM prefetch_result WHERE id = 1")
    suspend fun get(): PrefetchResultEntity?

    @Query("SELECT * FROM prefetch_result WHERE id = 1")
    fun observe(): Flow<PrefetchResultEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PrefetchResultEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: PrefetchResultEntity)
}

@Database(
    entities = [
        ImagePermissionEntity::class,
        ReadRecordEntity::class,
        OperationCounterEntity::class,
        CachePolicyEntity::class,
        PreferencesEntity::class,
        PrefetchResultEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class UserStateDatabase : RoomDatabase() {
    abstract fun imagePermissionDao(): ImagePermissionDao
    abstract fun readRecordDao(): ReadRecordDao
    abstract fun operationCounterDao(): OperationCounterDao
    abstract fun cachePolicyDao(): CachePolicyDao
    abstract fun preferencesDao(): PreferencesDao
    abstract fun prefetchResultDao(): PrefetchResultDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `preferences` (" +
                        "`id` INTEGER NOT NULL, " +
                        "`prefetchEnabled` INTEGER NOT NULL DEFAULT 1, " +
                        "`prefetchDays` INTEGER NOT NULL DEFAULT 7, " +
                        "`prefetchCount` INTEGER NOT NULL DEFAULT 100, " +
                        "`prefetchMaxMimeMb` INTEGER NOT NULL DEFAULT 5, " +
                        "`prefetchWifiOnly` INTEGER NOT NULL DEFAULT 1, " +
                        "`prefetchIntervalMinutes` INTEGER NOT NULL DEFAULT 30, " +
                        "`themeMode` TEXT NOT NULL DEFAULT 'SYSTEM', " +
                        "`dynamicColor` INTEGER NOT NULL DEFAULT 1, " +
                        "`readingDensity` TEXT NOT NULL DEFAULT 'COMPACT', " +
                        "`revision` INTEGER NOT NULL DEFAULT 1, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `preferences` (" +
                        "`id`, `prefetchEnabled`, `prefetchDays`, `prefetchCount`, " +
                        "`prefetchMaxMimeMb`, `prefetchWifiOnly`, `prefetchIntervalMinutes`, " +
                        "`themeMode`, `dynamicColor`, `readingDensity`, `revision`" +
                        ") VALUES (1, 1, 7, 100, 5, 1, 30, 'SYSTEM', 1, 'COMPACT', 1)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `prefetch_result` (" +
                        "`id` INTEGER NOT NULL, " +
                        "`completed` INTEGER NOT NULL DEFAULT 0, " +
                        "`skipped` INTEGER NOT NULL DEFAULT 0, " +
                        "`failed` INTEGER NOT NULL DEFAULT 0, " +
                        "`pauseReason` TEXT NOT NULL DEFAULT 'NONE', " +
                        "`lastSuccessMillis` INTEGER, " +
                        "`notBeforeMillis` INTEGER, " +
                        "`consecutiveTransientFailures` INTEGER NOT NULL DEFAULT 0, " +
                        "`authFailedEpoch` INTEGER, " +
                        "`updatedAtMillis` INTEGER, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO `prefetch_result` (" +
                        "`id`, `completed`, `skipped`, `failed`, `pauseReason`, " +
                        "`lastSuccessMillis`, `notBeforeMillis`, `consecutiveTransientFailures`, " +
                        "`authFailedEpoch`, `updatedAtMillis`" +
                        ") VALUES (1, 0, 0, 0, 'NONE', NULL, NULL, 0, NULL, NULL)",
                )
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `read_record` ADD COLUMN `read` INTEGER NOT NULL DEFAULT 1")
            }
        }
    }
}
