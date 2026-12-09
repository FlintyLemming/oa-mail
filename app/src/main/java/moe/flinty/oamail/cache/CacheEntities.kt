package moe.flinty.oamail.cache

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import moe.flinty.oamail.core.AttachmentPresence

enum class CacheBodyState { METADATA_ONLY, STAGING, READY }

enum class CacheObjectKind { MIME, HTML, TEXT, CID, ATTACHMENT, SHARE, TEMP }

class CacheTypeConverters {
    @TypeConverter
    fun fromAttachmentPresence(value: AttachmentPresence): String = value.name

    @TypeConverter
    fun toAttachmentPresence(value: String): AttachmentPresence = AttachmentPresence.valueOf(value)

    @TypeConverter
    fun fromCacheBodyState(value: CacheBodyState): String = value.name

    @TypeConverter
    fun toCacheBodyState(value: String): CacheBodyState = CacheBodyState.valueOf(value)

    @TypeConverter
    fun fromCacheObjectKind(value: CacheObjectKind): String = value.name

    @TypeConverter
    fun toCacheObjectKind(value: String): CacheObjectKind = CacheObjectKind.valueOf(value)
}

@Entity(
    tableName = "mail",
    indices = [
        Index(value = ["sentAtMillis", "id"]),
        Index(value = ["bodyState"]),
        Index(value = ["lastAccessMillis"]),
    ],
)
data class MailEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "sourceId")
    val sourceId: String,
    @ColumnInfo(name = "sentAtMillis")
    val sentAtMillis: Long?,
    @ColumnInfo(name = "archivedAtMillis")
    val archivedAtMillis: Long?,
    @ColumnInfo(name = "subject")
    val subject: String?,
    @ColumnInfo(name = "senderAddress")
    val senderAddress: String?,
    @ColumnInfo(name = "senderName")
    val senderName: String?,
    @ColumnInfo(name = "recipientsJson")
    val recipientsJson: String,
    @ColumnInfo(name = "attachmentPresence")
    val attachmentPresence: AttachmentPresence,
    @ColumnInfo(name = "sizeBytes")
    val sizeBytes: Long?,
    @ColumnInfo(name = "storagePath")
    val storagePath: String?,
    @ColumnInfo(name = "completeness")
    val completeness: String,
    @ColumnInfo(name = "bodyState")
    val bodyState: CacheBodyState,
    @ColumnInfo(name = "searchText")
    val searchText: String,
    @ColumnInfo(name = "searchFolded")
    val searchFolded: String,
    @ColumnInfo(name = "lastAccessMillis")
    val lastAccessMillis: Long,
    @ColumnInfo(name = "openedByUser")
    val openedByUser: Boolean,
    @ColumnInfo(name = "prefetchedAtMillis")
    val prefetchedAtMillis: Long?,
)

@Entity(tableName = "source")
data class SourceEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "updatedAtMillis")
    val updatedAtMillis: Long,
)

@Entity(
    tableName = "mail_source",
    primaryKeys = ["mailId", "sourceId"],
    indices = [
        Index(value = ["sourceId"]),
    ],
)
data class MailSourceEntity(
    @ColumnInfo(name = "mailId")
    val mailId: String,
    @ColumnInfo(name = "sourceId")
    val sourceId: String,
)

@Entity(
    tableName = "cache_object",
    indices = [
        Index(value = ["mailId"]),
        Index(value = ["committed", "generation"]),
        Index(value = ["kind"]),
    ],
)
data class CacheObjectEntity(
    @PrimaryKey
    @ColumnInfo(name = "objectId")
    val objectId: String,
    @ColumnInfo(name = "mailId")
    val mailId: String?,
    @ColumnInfo(name = "kind")
    val kind: CacheObjectKind,
    @ColumnInfo(name = "relativeId")
    val relativeId: String,
    @ColumnInfo(name = "plaintextLength")
    val plaintextLength: Long,
    @ColumnInfo(name = "physicalBytes")
    val physicalBytes: Long,
    @ColumnInfo(name = "committed")
    val committed: Boolean,
    @ColumnInfo(name = "generation")
    val generation: Long,
)

@Entity(tableName = "body_manifest")
data class BodyManifestEntity(
    @PrimaryKey
    @ColumnInfo(name = "mailId")
    val mailId: String,
    @ColumnInfo(name = "mimeObjectId")
    val mimeObjectId: String,
    @ColumnInfo(name = "htmlObjectId")
    val htmlObjectId: String?,
    @ColumnInfo(name = "textObjectId")
    val textObjectId: String?,
    @ColumnInfo(name = "cidMapJson")
    val cidMapJson: String,
    @ColumnInfo(name = "attachmentsJson")
    val attachmentsJson: String,
    @ColumnInfo(name = "headersJson", defaultValue = "{}")
    val headersJson: String = "{}",
    @ColumnInfo(name = "externalImagesJson", defaultValue = "{}")
    val externalImagesJson: String = "{}",
    @ColumnInfo(name = "generation")
    val generation: Long,
    @ColumnInfo(name = "committedAtMillis")
    val committedAtMillis: Long,
)

@Entity(
    tableName = "attachment",
    indices = [
        Index(value = ["mailId"]),
        Index(value = ["objectId"]),
    ],
)
data class AttachmentEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "mailId")
    val mailId: String,
    @ColumnInfo(name = "remoteAttachmentId")
    val remoteAttachmentId: String?,
    @ColumnInfo(name = "partId")
    val partId: String?,
    @ColumnInfo(name = "filename")
    val filename: String,
    @ColumnInfo(name = "mimeType")
    val mimeType: String?,
    @ColumnInfo(name = "sizeBytes")
    val sizeBytes: Long?,
    @ColumnInfo(name = "storagePath")
    val storagePath: String?,
    @ColumnInfo(name = "objectId")
    val objectId: String?,
    @ColumnInfo(name = "embedded")
    val embedded: Boolean,
    @ColumnInfo(name = "sha256")
    val sha256: String?,
)
