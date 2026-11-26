package app.sweepphoto.data.db

import androidx.room.Entity
import androidx.room.Index

/**
 * Room v1 metadata index. The system MediaStore stays the single source of truth; this table is
 * only the app-side index used for dated browsing and analysis caching (DEVELOPMENT §3.2/§6).
 *
 * Identity is (volumeName, mediaId); file paths are never used as identity.
 */
@Entity(
    tableName = "media_items",
    primaryKeys = ["volumeName", "mediaId"],
    indices = [Index("dateKey"), Index("availability")]
)
data class MediaItemEntity(
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    val providerVersion: String?,
    val generationModified: String?,
    val sizeBytes: Long,
    val mimeType: String?,
    val width: Int,
    val height: Int,
    /** Effective epoch millis used for [dateKey] ([DateSource] records which column it came from). */
    val takenAtMs: Long,
    /** ISO local date (yyyy-MM-dd), computed with the device time zone at index time. */
    val dateKey: String,
    val dateSource: DateSource,
    /** Offset is unknown for MediaStore DATE_TAKEN; EXIF offset supplement is deferred (D7). */
    val utcOffsetSeconds: Int?,
    val bucketId: Long?,
    val bucketName: String?,
    val formatSafety: FormatSafety,
    val availability: Availability,
    val indexedAtMs: Long
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}

/** Cache unit for analysis (DEVELOPMENT §6); written from D4 on. */
@Entity(
    tableName = "photo_features",
    primaryKeys = ["volumeName", "mediaId", "sourceRevision", "algorithmVersion"],
    indices = [Index("analyzedAtMs")]
)
data class PhotoFeatureEntity(
    val volumeName: String,
    val mediaId: Long,
    val sourceRevision: String,
    val algorithmVersion: Int,
    val embeddingVersion: String,
    val embedding: ByteArray?,
    val aestheticVersion: String?,
    val nimaDistribution: ByteArray?,
    val nimaMean: Float?,
    val aestheticStatus: String,
    val qualitySignals: String?,
    val validity: String?,
    val status: String,
    val error: String?,
    val analyzedAtMs: Long
)

/** Similar group produced by grouping (written from D4/D5 on). */
@Entity(
    tableName = "similar_groups",
    primaryKeys = ["groupId"],
    indices = [Index("scopeKey"), Index("day")]
)
data class SimilarGroupEntity(
    val groupId: String,
    val scopeKey: String,
    val day: String,
    val revision: Int,
    val algorithmVersion: Int,
    val recommendedVolumeName: String?,
    val recommendedMediaId: Long?,
    val confidence: Float?,
    /** Defect-signal rule version used for this group's recommendation; 0 when never checked. */
    val defectRuleVersion: Int = 0,
    /** Internal aggregate of eye/defect checks; JSON, never shown in UI (ADR-0019). */
    val qualitySummary: String? = null,
    val createdAtMs: Long
)

@Entity(
    tableName = "similar_group_members",
    primaryKeys = ["groupId", "volumeName", "mediaId"],
    indices = [Index(value = ["groupId", "position"])]
)
data class SimilarGroupMemberEntity(
    val groupId: String,
    val volumeName: String,
    val mediaId: Long,
    val position: Int
)

/** One analysis batch; recovery fields are filled in when the analysis controller lands (D4). */
@Entity(tableName = "analysis_jobs", primaryKeys = ["jobId"])
data class AnalysisJobEntity(
    val jobId: String,
    val scopeKey: String,
    val startDateKey: String,
    val endDateKey: String,
    val permissionEpoch: Int,
    val algorithmVersion: Int,
    val state: AnalysisJobState,
    val currentDay: String?,
    val processedCount: Int,
    val totalCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val retryAfterMs: Long?
)

/** User-visible decision; KEEP and PENDING are mutually exclusive (DEVELOPMENT §6). */
@Entity(
    tableName = "photo_decisions",
    primaryKeys = ["volumeName", "mediaId"],
    indices = [Index("decision"), Index("sourceRevision")]
)
data class PhotoDecisionEntity(
    val volumeName: String,
    val mediaId: Long,
    val sourceRevision: String,
    val decision: PhotoDecision,
    val decidedAtMs: Long,
    val decisionRevision: Int,
    val originGroupId: String?
)
