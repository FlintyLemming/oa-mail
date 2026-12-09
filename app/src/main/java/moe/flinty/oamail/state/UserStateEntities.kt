package moe.flinty.oamail.state

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

const val DEFAULT_CACHE_LIMIT_BYTES: Long = 536_870_912L

@Entity(tableName = "image_permission")
data class ImagePermissionEntity(
    @PrimaryKey
    @ColumnInfo(name = "sender")
    val sender: String,
)

@Entity(tableName = "read_record")
data class ReadRecordEntity(
    @PrimaryKey
    @ColumnInfo(name = "mailId")
    val mailId: String,
    @ColumnInfo(name = "version")
    val version: Long,
    @ColumnInfo(name = "read", defaultValue = "1")
    val read: Boolean = true,
)

@Entity(tableName = "operation_counter")
data class OperationCounterEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: Int = 1,
    @ColumnInfo(name = "value")
    val value: Long,
)

@Entity(tableName = "cache_policy")
data class CachePolicyEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: Int = 1,
    @ColumnInfo(name = "limitBytes", defaultValue = "536870912")
    val limitBytes: Long = DEFAULT_CACHE_LIMIT_BYTES,
    @ColumnInfo(name = "cacheGeneration", defaultValue = "1")
    val cacheGeneration: Long = 1L,
)

@Entity(tableName = "preferences")
data class PreferencesEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: Int = 1,
    @ColumnInfo(name = "prefetchEnabled", defaultValue = "1")
    val prefetchEnabled: Boolean = true,
    @ColumnInfo(name = "prefetchDays", defaultValue = "7")
    val prefetchDays: Int = DEFAULT_PREFETCH_DAYS,
    @ColumnInfo(name = "prefetchCount", defaultValue = "100")
    val prefetchCount: Int = DEFAULT_PREFETCH_COUNT,
    @ColumnInfo(name = "prefetchMaxMimeMb", defaultValue = "5")
    val prefetchMaxMimeMb: Int = DEFAULT_PREFETCH_MAX_MIME_MB,
    @ColumnInfo(name = "prefetchWifiOnly", defaultValue = "1")
    val prefetchWifiOnly: Boolean = true,
    @ColumnInfo(name = "prefetchIntervalMinutes", defaultValue = "30")
    val prefetchIntervalMinutes: Long = DEFAULT_PREFETCH_INTERVAL_MINUTES,
    @ColumnInfo(name = "themeMode", defaultValue = "SYSTEM")
    val themeMode: String = ThemeMode.SYSTEM.name,
    @ColumnInfo(name = "dynamicColor", defaultValue = "1")
    val dynamicColor: Boolean = true,
    @ColumnInfo(name = "readingDensity", defaultValue = "COMPACT")
    val readingDensity: String = ReadingDensity.COMPACT.name,
    @ColumnInfo(name = "revision", defaultValue = "1")
    val revision: Long = 1L,
)

@Entity(tableName = "prefetch_result")
data class PrefetchResultEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: Int = 1,
    @ColumnInfo(name = "completed", defaultValue = "0")
    val completed: Int = 0,
    @ColumnInfo(name = "skipped", defaultValue = "0")
    val skipped: Int = 0,
    @ColumnInfo(name = "failed", defaultValue = "0")
    val failed: Int = 0,
    @ColumnInfo(name = "pauseReason", defaultValue = "NONE")
    val pauseReason: String = "NONE",
    @ColumnInfo(name = "lastSuccessMillis")
    val lastSuccessMillis: Long? = null,
    @ColumnInfo(name = "notBeforeMillis")
    val notBeforeMillis: Long? = null,
    @ColumnInfo(name = "consecutiveTransientFailures", defaultValue = "0")
    val consecutiveTransientFailures: Int = 0,
    @ColumnInfo(name = "authFailedEpoch")
    val authFailedEpoch: Long? = null,
    @ColumnInfo(name = "updatedAtMillis")
    val updatedAtMillis: Long? = null,
)
