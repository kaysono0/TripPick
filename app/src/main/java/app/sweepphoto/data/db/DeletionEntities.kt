package app.sweepphoto.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * Deletion batch log (D6_HANDOFF §5). Deliberately independent from the analysis caches: deleting
 * photos must remain auditable even after features/groups are pruned.
 */
@Entity(
    tableName = "deletion_batches",
    primaryKeys = ["batchId"],
    indices = [Index("state")]
)
data class DeletionBatchEntity(
    val batchId: String,
    val state: DeletionBatchState,
    /**
     * Workflow origin; the SQL default marks pre-v3 rows as [DeletionBatchOrigin.LEGACY_PENDING].
     * `markSystemPending` dispatches its revalidation by this value.
     */
    @ColumnInfo(defaultValue = "'LEGACY_PENDING'")
    val origin: DeletionBatchOrigin = DeletionBatchOrigin.LEGACY_PENDING,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /** Permission state (MediaPermissionState ordinal) captured when the batch was prepared. */
    val permissionEpoch: Int,
    val totalCount: Int,
    val deletedCount: Int,
    val remainedCount: Int,
    val unverifiedCount: Int,
    val cancelled: Boolean
)

/** Per-item deletion outcome; only a system-approved + verified-missing item becomes [DeletionItemState.DELETED]. */
@Entity(
    tableName = "deletion_items",
    primaryKeys = ["batchId", "volumeName", "mediaId"],
    indices = [Index("batchId"), Index("state")]
)
data class DeletionItemEntity(
    val batchId: String,
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    /** sourceRevision frozen at prepare time; a changed file invalidates the unstarted plan. */
    val sourceRevision: String,
    val state: DeletionItemState,
    val resultAtMs: Long?,
    val error: String?
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}
