package app.sweepphoto.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * Cache DAO for `photo_features` (D5_HANDOFF §4). A row is written per analysed photo (VALID) or
 * per failed analysis (FAILED); lookup matches the exact (volume, mediaId, sourceRevision,
 * algorithmVersion) identity so a changed file or new algorithm version is never reused.
 */
@Dao
abstract class PhotoFeatureDao {

    @Upsert
    abstract suspend fun upsert(feature: PhotoFeatureEntity)

    @Upsert
    abstract suspend fun upsertAll(features: List<PhotoFeatureEntity>)

    @Query(
        "SELECT * FROM photo_features WHERE volumeName = :volumeName AND mediaId = :mediaId " +
            "AND sourceRevision = :sourceRevision AND algorithmVersion = :algorithmVersion LIMIT 1"
    )
    abstract suspend fun find(
        volumeName: String,
        mediaId: Long,
        sourceRevision: String,
        algorithmVersion: Int
    ): PhotoFeatureEntity?

    /** All cache rows for one algorithm version; callers filter by scope/sourceRevision. */
    @Query("SELECT * FROM photo_features WHERE algorithmVersion = :algorithmVersion")
    abstract suspend fun allForAlgorithm(algorithmVersion: Int): List<PhotoFeatureEntity>

    /**
     * ADR-0019 Phase B: enrich the exact cache row for this photo with its internal quality signals
     * (eye evidence JSON). Only the `qualitySignals` column changes: the cache identity
     * (volumeName/mediaId/sourceRevision/algorithmVersion) and every cache read path stay untouched.
     *
     * @return number of rows updated (0 when the source/algorithm changed and the cache row no longer
     *   matches; the signal is best-effort cache enrichment, never a reason to fail analysis).
     */
    @Query(
        "UPDATE photo_features SET qualitySignals = :qualitySignals " +
            "WHERE volumeName = :volumeName AND mediaId = :mediaId " +
            "AND sourceRevision = :sourceRevision AND algorithmVersion = :algorithmVersion"
    )
    abstract suspend fun updateQualitySignals(
        volumeName: String,
        mediaId: Long,
        sourceRevision: String,
        algorithmVersion: Int,
        qualitySignals: String?
    ): Int

    /**
     * Home cover showcase (SWP-001-20261026-29): the highest cached NIMA aesthetic scores in the
     * current scope, joined with the metadata index so the result is ready to render (uri/day).
     * Includes photos of similar groups and single-photo groups; the cover-suitability filter
     * (screenshots / extreme aspect / tiny images) and the group-winner priority live in
     * [app.sweepphoto.data.workspace.HomeShowcasePolicy].
     */
    @Query(
        """
        SELECT m.volumeName AS volumeName, m.mediaId AS mediaId, m.uri AS uri,
               m.dateKey AS dateKey, m.bucketName AS bucketName,
               m.width AS width, m.height AS height, f.nimaMean AS nimaMean
        FROM photo_features f
        INNER JOIN media_items m
            ON m.volumeName = f.volumeName AND m.mediaId = f.mediaId
        WHERE f.algorithmVersion = :algorithmVersion
          AND f.status = 'VALID'
          AND f.nimaMean IS NOT NULL
          AND m.availability = 'AVAILABLE'
          AND m.dateKey >= :startDateKey AND m.dateKey <= :endDateKey
          AND f.sourceRevision = COALESCE(
              m.generationModified, m.providerVersion,
              'size:' || m.sizeBytes || ';taken:' || m.takenAtMs)
        ORDER BY f.nimaMean DESC
        LIMIT :limit
        """
    )
    abstract suspend fun topAestheticInScope(
        algorithmVersion: Int,
        startDateKey: String,
        endDateKey: String,
        limit: Int
    ): List<AestheticPhotoRow>
}

/** Row returned by [PhotoFeatureDao.topAestheticInScope]; `nimaMean` is non-null by the query. */
data class AestheticPhotoRow(
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    val dateKey: String,
    val bucketName: String?,
    val width: Int,
    val height: Int,
    val nimaMean: Float?
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}
