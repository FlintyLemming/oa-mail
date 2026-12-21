package moe.flinty.oamail.cache

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteQuery
import moe.flinty.oamail.core.AttachmentPresence

@Dao
interface MailDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MailEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<MailEntity>)

    @Query("SELECT * FROM mail WHERE id = :id")
    suspend fun findById(id: String): MailEntity?

    @Query("SELECT * FROM mail WHERE id IN (:ids)")
    suspend fun findByIds(ids: List<String>): List<MailEntity>

    @Query("SELECT * FROM mail ORDER BY sentAtMillis DESC, id ASC LIMIT :limit OFFSET :offset")
    suspend fun listNewestFirst(limit: Int, offset: Int): List<MailEntity>

    @RawQuery
    suspend fun searchRaw(query: SupportSQLiteQuery): List<MailEntity>

    @RawQuery
    suspend fun countRaw(query: SupportSQLiteQuery): Long

    @Query("SELECT * FROM mail WHERE bodyState = :bodyState")
    suspend fun findByBodyState(bodyState: CacheBodyState): List<MailEntity>

    @Query("SELECT id FROM mail WHERE bodyState = :bodyState")
    suspend fun findIdsByBodyState(bodyState: CacheBodyState): List<String>

    @Query("SELECT id FROM mail WHERE id IN (:ids)")
    suspend fun findExistingIds(ids: List<String>): List<String>

    @Query("SELECT COUNT(*) FROM mail")
    suspend fun count(): Int

    @Query(
        "UPDATE mail SET bodyState = :bodyState, " +
            "prefetchedAtMillis = COALESCE(prefetchedAtMillis, :prefetchedAtMillis) " +
            "WHERE id = :id",
    )
    suspend fun updateBodyState(
        id: String,
        bodyState: CacheBodyState,
        prefetchedAtMillis: Long? = null,
    ): Int

    @Query(
        "UPDATE mail SET bodyState = :bodyState, attachmentPresence = :attachmentPresence, " +
            "searchText = :searchText, searchFolded = :searchFolded, " +
            "prefetchedAtMillis = COALESCE(prefetchedAtMillis, :prefetchedAtMillis) " +
            "WHERE id = :id",
    )
    suspend fun updateBodyReadyMetadata(
        id: String,
        bodyState: CacheBodyState,
        attachmentPresence: AttachmentPresence,
        searchText: String,
        searchFolded: String,
        prefetchedAtMillis: Long? = null,
    ): Int

    @Query("UPDATE mail SET openedByUser = 1, lastAccessMillis = :lastAccessMillis WHERE id = :id")
    suspend fun markOpened(id: String, lastAccessMillis: Long): Int

    @Query("UPDATE mail SET lastAccessMillis = :lastAccessMillis WHERE id = :id")
    suspend fun updateLastAccess(id: String, lastAccessMillis: Long): Int

    @Query("DELETE FROM mail WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("DELETE FROM mail WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>): Int
}

@Dao
interface SourceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<SourceEntity>)

    @Query("SELECT * FROM source ORDER BY name ASC, id ASC")
    suspend fun getAll(): List<SourceEntity>

    @Query("SELECT MAX(updatedAtMillis) FROM source")
    suspend fun maxUpdatedAtMillis(): Long?

    @Query("DELETE FROM source")
    suspend fun deleteAll()
}

@Dao
interface MailSourceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun upsertAll(entities: List<MailSourceEntity>)

    @Query("SELECT sourceId FROM mail_source WHERE mailId = :mailId ORDER BY sourceId ASC")
    suspend fun findSourcesForMail(mailId: String): List<String>

    @Query("SELECT mailId FROM mail_source WHERE sourceId = :sourceId")
    suspend fun findMailIdsForSource(sourceId: String): List<String>

    @Query("DELETE FROM mail_source WHERE mailId = :mailId")
    suspend fun deleteForMail(mailId: String): Int

    @Query("DELETE FROM mail_source WHERE mailId IN (:mailIds)")
    suspend fun deleteForMails(mailIds: List<String>): Int
}

@Dao
interface CacheObjectDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CacheObjectEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<CacheObjectEntity>)

    @Query("SELECT * FROM cache_object WHERE objectId = :objectId")
    suspend fun findById(objectId: String): CacheObjectEntity?

    @Query("SELECT * FROM cache_object WHERE mailId = :mailId")
    suspend fun findByMailId(mailId: String): List<CacheObjectEntity>

    @Query("SELECT * FROM cache_object WHERE mailId IN (:mailIds)")
    suspend fun findByMailIds(mailIds: List<String>): List<CacheObjectEntity>

    @Query("SELECT * FROM cache_object")
    suspend fun findAll(): List<CacheObjectEntity>

    @Query("SELECT * FROM cache_object WHERE committed = 0")
    suspend fun findUncommitted(): List<CacheObjectEntity>

    @Query("SELECT * FROM cache_object WHERE kind = :kind")
    suspend fun findByKind(kind: CacheObjectKind): List<CacheObjectEntity>

    @Query("UPDATE cache_object SET committed = 1 WHERE objectId IN (:objectIds)")
    suspend fun markCommitted(objectIds: List<String>): Int

    @Query("DELETE FROM cache_object WHERE objectId = :objectId")
    suspend fun deleteById(objectId: String): Int

    @Query("DELETE FROM cache_object WHERE mailId = :mailId")
    suspend fun deleteByMailId(mailId: String): Int

    @Query("DELETE FROM cache_object WHERE mailId IN (:mailIds)")
    suspend fun deleteByMailIds(mailIds: List<String>): Int
}

@Dao
interface BodyManifestDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: BodyManifestEntity)

    @Query("SELECT * FROM body_manifest WHERE mailId = :mailId")
    suspend fun findByMailId(mailId: String): BodyManifestEntity?

    @Query("SELECT * FROM body_manifest WHERE mailId IN (:mailIds)")
    suspend fun findByMailIds(mailIds: List<String>): List<BodyManifestEntity>

    @Query("SELECT * FROM body_manifest")
    suspend fun findAll(): List<BodyManifestEntity>

    @Query("DELETE FROM body_manifest WHERE mailId = :mailId")
    suspend fun deleteByMailId(mailId: String): Int

    @Query("DELETE FROM body_manifest WHERE mailId IN (:mailIds)")
    suspend fun deleteByMailIds(mailIds: List<String>): Int
}

@Dao
interface AttachmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<AttachmentEntity>)

    @Query("SELECT * FROM attachment WHERE mailId = :mailId ORDER BY id ASC")
    suspend fun findByMailId(mailId: String): List<AttachmentEntity>

    @Query("SELECT * FROM attachment WHERE mailId IN (:mailIds)")
    suspend fun findByMailIds(mailIds: List<String>): List<AttachmentEntity>

    @Query("SELECT * FROM attachment")
    suspend fun findAll(): List<AttachmentEntity>

    @Query("UPDATE attachment SET objectId = :objectId WHERE id = :id")
    suspend fun updateObjectId(id: String, objectId: String?): Int

    @Query("DELETE FROM attachment WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("DELETE FROM attachment WHERE mailId = :mailId")
    suspend fun deleteByMailId(mailId: String): Int

    @Query("DELETE FROM attachment WHERE mailId IN (:mailIds)")
    suspend fun deleteByMailIds(mailIds: List<String>): Int
}

@Database(
    entities = [
        MailEntity::class,
        SourceEntity::class,
        MailSourceEntity::class,
        CacheObjectEntity::class,
        BodyManifestEntity::class,
        AttachmentEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(CacheTypeConverters::class)
abstract class MailCacheDatabase : RoomDatabase() {
    abstract fun mailDao(): MailDao
    abstract fun sourceDao(): SourceDao
    abstract fun mailSourceDao(): MailSourceDao
    abstract fun cacheObjectDao(): CacheObjectDao
    abstract fun bodyManifestDao(): BodyManifestDao
    abstract fun attachmentDao(): AttachmentDao
}
