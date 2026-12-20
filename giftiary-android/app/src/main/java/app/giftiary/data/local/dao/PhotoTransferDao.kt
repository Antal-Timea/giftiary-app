package app.giftiary.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.giftiary.data.local.entity.PhotoTransferEntity
import app.giftiary.data.local.entity.PhotoTransferKind
import app.giftiary.data.local.entity.SyncEntityType
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.util.UUID

@Dao
interface PhotoTransferDao {

    /** A newer decision about the same photo replaces the older one. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(transfer: PhotoTransferEntity)

    @Query("SELECT * FROM photo_transfer WHERE path = :path AND ownerUserId = :ownerUserId")
    suspend fun find(path: String, ownerUserId: UUID): PhotoTransferEntity?

    /** One owner's transfers of one kind, oldest first. */
    @Query("SELECT * FROM photo_transfer WHERE ownerUserId = :ownerUserId AND kind = :kind ORDER BY createdAt, path")
    suspend fun getAll(ownerUserId: UUID, kind: PhotoTransferKind): List<PhotoTransferEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM photo_transfer WHERE path = :path AND ownerUserId = :ownerUserId AND kind = :kind)")
    fun observeExists(path: String, ownerUserId: UUID, kind: PhotoTransferKind): Flow<Boolean>

    /** Whether any of the owner's gifts, gift ideas, people or wishes, deleted ones included, names the photo. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM gift WHERE ownerUserId = :ownerUserId AND photoPath = :path) " +
            "OR EXISTS(SELECT 1 FROM gift_idea WHERE ownerUserId = :ownerUserId AND photoPath = :path) " +
            "OR EXISTS(SELECT 1 FROM person WHERE ownerUserId = :ownerUserId AND photoPath = :path) " +
            "OR EXISTS(SELECT 1 FROM wish WHERE ownerUserId = :ownerUserId AND photoPath = :path)",
    )
    suspend fun isNamed(path: String, ownerUserId: UUID): Boolean

    @Query("DELETE FROM photo_transfer WHERE path = :path AND ownerUserId = :ownerUserId AND kind = 'UPLOAD'")
    suspend fun deleteUpload(path: String, ownerUserId: UUID): Int

    /** Queues the deletion of an uploaded object no row here names, in one statement with that check. */
    @Query(
        "INSERT OR IGNORE INTO photo_transfer (path, ownerUserId, entityType, entityId, kind, createdAt, attemptCount, lastErrorCode) " +
            "SELECT :path, :ownerUserId, :entityType, :entityId, 'DELETE', :now, 0, NULL WHERE NOT (" +
            "EXISTS(SELECT 1 FROM gift WHERE ownerUserId = :ownerUserId AND photoPath = :path) " +
            "OR EXISTS(SELECT 1 FROM gift_idea WHERE ownerUserId = :ownerUserId AND photoPath = :path) " +
            "OR EXISTS(SELECT 1 FROM person WHERE ownerUserId = :ownerUserId AND photoPath = :path) " +
            "OR EXISTS(SELECT 1 FROM wish WHERE ownerUserId = :ownerUserId AND photoPath = :path))",
    )
    suspend fun queueUnnamedDeletion(path: String, ownerUserId: UUID, entityType: SyncEntityType, entityId: UUID, now: Instant): Long

    /**
     * Queues [path]'s upload again, for a stale reference: only while a row of the owner that is not
     * deleted names it and no transfer for it waits. One statement, so a removal committing
     * meanwhile (which queues the photo's deletion) is never overwritten, and a second call queues
     * nothing. Returns -1 when nothing was queued.
     */
    @Query(
        "INSERT OR IGNORE INTO photo_transfer (path, ownerUserId, entityType, entityId, kind, createdAt, attemptCount, lastErrorCode) " +
            "SELECT :path, :ownerUserId, entityType, entityId, 'UPLOAD', :now, 0, NULL FROM (" +
            "SELECT 'GIFT' AS entityType, id AS entityId FROM gift WHERE ownerUserId = :ownerUserId AND photoPath = :path AND deletedAt IS NULL " +
            "UNION ALL SELECT 'GIFT_IDEA', id FROM gift_idea WHERE ownerUserId = :ownerUserId AND photoPath = :path AND deletedAt IS NULL " +
            "UNION ALL SELECT 'PERSON', id FROM person WHERE ownerUserId = :ownerUserId AND photoPath = :path AND deletedAt IS NULL " +
            "UNION ALL SELECT 'WISH', id FROM wish WHERE ownerUserId = :ownerUserId AND photoPath = :path AND deletedAt IS NULL" +
            ") LIMIT 1",
    )
    suspend fun queueRecoveryUpload(path: String, ownerUserId: UUID, now: Instant): Long

    @Query("SELECT path FROM photo_transfer WHERE ownerUserId = :ownerUserId")
    suspend fun getPaths(ownerUserId: UUID): List<String>

    @Query("DELETE FROM photo_transfer WHERE path = :path AND ownerUserId = :ownerUserId")
    suspend fun delete(path: String, ownerUserId: UUID)

    @Query(
        "UPDATE photo_transfer SET attemptCount = attemptCount + 1, lastErrorCode = :errorCode " +
            "WHERE path = :path AND ownerUserId = :ownerUserId",
    )
    suspend fun recordFailure(path: String, ownerUserId: UUID, errorCode: String)
}
