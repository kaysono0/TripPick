package app.sweepphoto.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/** One PENDING decision joined with its indexed media facts, for the S15 pending list. */
data class PendingDeletionRow(
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    val dateKey: String,
    val sizeBytes: Long,
    val takenAtMs: Long,
    val generationModified: String?,
    val providerVersion: String?,
    val formatSafety: FormatSafety,
    val availability: Availability,
    /** sourceRevision frozen on the PENDING decision row (M1); compared with the current item. */
    val decisionSourceRevision: String?,
    val decisionRevision: Int,
    @ColumnInfo(name = "decidedAtMs") val decidedAtMs: Long
)

/** Home cleanup line: verified deletions inside a rolling window, with their indexed file sizes. */
data class RecentDeletionStats(
    val deletedCount: Int,
    val deletedBytes: Long
)

/** Batch/item log DAO for the D6 deletion coordinator (D6_HANDOFF §5). */
@Dao
abstract class DeletionDao {

    @Upsert
    abstract suspend fun upsertBatch(batch: DeletionBatchEntity)

    @Upsert
    abstract suspend fun upsertItems(items: List<DeletionItemEntity>)

    @Query("SELECT * FROM deletion_batches WHERE batchId = :batchId")
    abstract suspend fun batch(batchId: String): DeletionBatchEntity?

    @Query("SELECT * FROM deletion_batches ORDER BY createdAtMs DESC LIMIT 1")
    abstract suspend fun latestBatch(): DeletionBatchEntity?

    @Query("SELECT * FROM deletion_batches WHERE state IN (:states) ORDER BY createdAtMs DESC")
    abstract suspend fun batchesInStates(states: List<DeletionBatchState>): List<DeletionBatchEntity>

    @Query("SELECT * FROM deletion_items WHERE batchId = :batchId ORDER BY volumeName, mediaId")
    abstract suspend fun items(batchId: String): List<DeletionItemEntity>

    /** Items of batches that currently lock decision edits (SYSTEM_PENDING/RECONCILING). */
    @Query(
        "SELECT i.* FROM deletion_items i INNER JOIN deletion_batches b ON b.batchId = i.batchId " +
            "WHERE b.state IN (:lockingStates)"
    )
    abstract suspend fun lockedItems(lockingStates: List<DeletionBatchState>): List<DeletionItemEntity>

    /**
     * Only verified system deletions count (state DELETED); cancelled, remained and unverified
     * items never claim released space. The window runs on the per-item verification time.
     */
    @Query(
        "SELECT COUNT(*) AS deletedCount, COALESCE(SUM(m.sizeBytes), 0) AS deletedBytes " +
            "FROM deletion_items i INNER JOIN media_items m " +
            "ON m.volumeName = i.volumeName AND m.mediaId = i.mediaId " +
            "WHERE i.state = 'DELETED' AND i.resultAtMs >= :sinceMs"
    )
    abstract suspend fun recentDeletionStats(sinceMs: Long): RecentDeletionStats

    /** PENDING decisions joined with the media index, newest capture day first. */
    @Query(
        "SELECT m.volumeName AS volumeName, m.mediaId AS mediaId, m.uri AS uri, " +
            "m.dateKey AS dateKey, m.sizeBytes AS sizeBytes, m.takenAtMs AS takenAtMs, " +
            "m.generationModified AS generationModified, m.providerVersion AS providerVersion, " +
            "m.formatSafety AS formatSafety, m.availability AS availability, " +
            "d.sourceRevision AS decisionSourceRevision, " +
            "d.decisionRevision AS decisionRevision, d.decidedAtMs AS decidedAtMs " +
            "FROM photo_decisions d INNER JOIN media_items m " +
            "ON m.volumeName = d.volumeName AND m.mediaId = d.mediaId " +
            "WHERE d.decision = :pending " +
            "ORDER BY m.dateKey DESC, d.decidedAtMs DESC, m.mediaId DESC"
    )
    abstract suspend fun pendingRows(pending: PhotoDecision): List<PendingDeletionRow>
}
