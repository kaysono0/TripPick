package app.sweepphoto.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Lightweight date header: one row per calendar day with visible photo count/size. */
data class DaySummary(
    val dateKey: String,
    @ColumnInfo(name = "photoCount") val photoCount: Int,
    @ColumnInfo(name = "totalBytes") val totalBytes: Long
)

/** Minimal projection used for the change/missing reconciliation of a full metadata scan. */
data class ExistingMediaItem(
    val volumeName: String,
    val mediaId: Long,
    val generationModified: String?,
    val availability: Availability
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}

@Dao
abstract class MediaItemDao {

    @Upsert
    abstract suspend fun upsertAll(items: List<MediaItemEntity>)

    @Query("SELECT volumeName, mediaId, generationModified, availability FROM media_items")
    abstract suspend fun existingItems(): List<ExistingMediaItem>

    @Query("UPDATE media_items SET availability = :availability, indexedAtMs = :indexedAtMs WHERE volumeName = :volumeName AND mediaId = :mediaId")
    abstract suspend fun updateAvailability(
        volumeName: String,
        mediaId: Long,
        availability: Availability,
        indexedAtMs: Long
    )

    /** Revoked access is not evidence that an original disappeared. */
    @Query("UPDATE media_items SET availability = 'INACCESSIBLE', indexedAtMs = :indexedAtMs WHERE availability = 'AVAILABLE'")
    abstract suspend fun markAvailableInaccessible(indexedAtMs: Long)

    /** Items that were AVAILABLE before a complete scan and are no longer visible. */
    @Transaction
    open suspend fun markMissing(items: List<ExistingMediaItem>, indexedAtMs: Long) {
        items.forEach { item ->
            updateAvailability(item.volumeName, item.mediaId, Availability.MISSING, indexedAtMs)
        }
    }

    @Query(
        "SELECT dateKey, COUNT(*) AS photoCount, COALESCE(SUM(sizeBytes), 0) AS totalBytes " +
            "FROM media_items WHERE availability = :availability " +
            "GROUP BY dateKey ORDER BY dateKey DESC"
    )
    abstract fun observeDaySummaries(availability: Availability): Flow<List<DaySummary>>

    @Query(
        "SELECT dateKey, COUNT(*) AS photoCount, COALESCE(SUM(sizeBytes), 0) AS totalBytes " +
            "FROM media_items WHERE availability = :availability " +
            "GROUP BY dateKey ORDER BY dateKey DESC"
    )
    abstract suspend fun daySummaries(availability: Availability): List<DaySummary>

    @Query(
        "SELECT * FROM media_items WHERE dateKey = :dateKey AND availability = :availability " +
            "ORDER BY takenAtMs DESC, mediaId DESC"
    )
    abstract fun observePhotosForDay(dateKey: String, availability: Availability): Flow<List<MediaItemEntity>>

    @Query(
        "SELECT * FROM media_items WHERE dateKey = :dateKey AND availability = :availability " +
            "ORDER BY takenAtMs DESC, mediaId DESC"
    )
    abstract suspend fun photosForDay(dateKey: String, availability: Availability): List<MediaItemEntity>

    @Query("SELECT COUNT(*) FROM media_items WHERE availability = :availability")
    abstract fun observePhotoCount(availability: Availability): Flow<Int>

    /**
     * Photos for the D5 workspace scope, in list order (newest day first, then newest photo).
     * ISO yyyy-MM-dd date keys compare correctly as strings; both bounds are inclusive.
     */
    @Query(
        "SELECT * FROM media_items WHERE dateKey BETWEEN :startDateKey AND :endDateKey " +
            "AND availability = :availability " +
            "ORDER BY dateKey DESC, takenAtMs DESC, mediaId DESC"
    )
    abstract suspend fun photosInRange(
        startDateKey: String,
        endDateKey: String,
        availability: Availability
    ): List<MediaItemEntity>

    /**
     * Available members of a saved group / analysis scope; at most 999 ids per call (callers chunk).
     * Rows whose source vanished ([Availability.MISSING]) are excluded so a verified D6 deletion can
     * never reappear in D5/home/workspace facts (ghost group members/decisions).
     */
    @Query("SELECT * FROM media_items WHERE mediaId IN (:mediaIds) AND availability = 'AVAILABLE'")
    abstract suspend fun photosByMediaIds(mediaIds: List<Long>): List<MediaItemEntity>

    /**
     * ADR-0009 selection review only: rows regardless of availability so a photo that became
     * unavailable/changed after selection can be reported as non-deletable instead of silently
     * disappearing from the S15 review list.
     */
    @Query("SELECT * FROM media_items WHERE mediaId IN (:mediaIds)")
    abstract suspend fun photosByMediaIdsIncludingMissing(mediaIds: List<Long>): List<MediaItemEntity>
}
