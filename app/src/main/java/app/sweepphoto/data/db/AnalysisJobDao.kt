package app.sweepphoto.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * DAO for `analysis_jobs` (D5_HANDOFF §4). Progress is persisted so an interrupted analysis is
 * visible after a restart; analysis rows are never used to overwrite user decisions.
 */
@Dao
abstract class AnalysisJobDao {

    @Upsert
    abstract suspend fun upsert(job: AnalysisJobEntity)

    @Query("SELECT * FROM analysis_jobs WHERE jobId = :jobId")
    abstract suspend fun find(jobId: String): AnalysisJobEntity?

    @Query(
        "UPDATE analysis_jobs SET state = :state, currentDay = :currentDay, " +
            "processedCount = :processed, totalCount = :total, updatedAtMs = :updatedAtMs, " +
            "retryAfterMs = :retryAfterMs WHERE jobId = :jobId"
    )
    abstract suspend fun updateProgress(
        jobId: String,
        state: AnalysisJobState,
        currentDay: String?,
        processed: Int,
        total: Int,
        updatedAtMs: Long,
        retryAfterMs: Long?
    )

    /**
     * Recovery on process start: a RUNNING row older than the grace window belongs to a process
     * that died, so it becomes PAUSED (facts preserved, nothing deleted and no auto restart).
     */
    @Query(
        "UPDATE analysis_jobs SET state = :paused, updatedAtMs = :updatedAtMs, retryAfterMs = NULL " +
            "WHERE state = :running AND updatedAtMs < :beforeMs"
    )
    abstract suspend fun markInterrupted(
        running: AnalysisJobState,
        paused: AnalysisJobState,
        beforeMs: Long,
        updatedAtMs: Long
    )
}
