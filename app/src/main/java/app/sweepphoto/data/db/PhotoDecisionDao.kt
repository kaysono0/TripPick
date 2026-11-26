package app.sweepphoto.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * DAO for `photo_decisions` (D5_HANDOFF §4/§5). This table is the durable user decision: KEEP or
 * the in-app PENDING mark, never a real file operation. Only the atomic save/undo transaction
 * writes it.
 */
@Dao
abstract class PhotoDecisionDao {

    @Upsert
    abstract suspend fun upsert(decision: PhotoDecisionEntity)

    @Upsert
    abstract suspend fun upsertAll(decisions: List<PhotoDecisionEntity>)

    @Query("SELECT * FROM photo_decisions WHERE mediaId IN (:mediaIds)")
    abstract suspend fun forMediaIds(mediaIds: List<Long>): List<PhotoDecisionEntity>

    @Query("SELECT * FROM photo_decisions WHERE volumeName = :volumeName AND mediaId = :mediaId")
    abstract suspend fun find(volumeName: String, mediaId: Long): PhotoDecisionEntity?

    @Query("DELETE FROM photo_decisions WHERE volumeName = :volumeName AND mediaId = :mediaId")
    abstract suspend fun delete(volumeName: String, mediaId: Long)

    @Query("SELECT * FROM photo_decisions WHERE decision = :decision ORDER BY decidedAtMs DESC")
    abstract suspend fun byDecision(decision: PhotoDecision): List<PhotoDecisionEntity>

    @Query("SELECT * FROM photo_decisions WHERE decision = 'PENDING' ORDER BY decidedAtMs DESC")
    abstract suspend fun allPending(): List<PhotoDecisionEntity>
}
