package app.sweepphoto.data.workspace

import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity

/** Shared builders for the pure data/controller tests. */
internal object WorkspaceFixtures {

    const val VOLUME = "external_primary"

    fun item(
        mediaId: Long,
        dateKey: String = "2026-10-22",
        generationModified: String? = "gen-$mediaId",
        formatSafety: FormatSafety = FormatSafety.STATIC_VERIFIED,
        availability: Availability = Availability.AVAILABLE
    ) = MediaItemEntity(
        volumeName = VOLUME,
        mediaId = mediaId,
        uri = "content://media/$VOLUME/images/media/$mediaId",
        providerVersion = "prov",
        generationModified = generationModified,
        sizeBytes = 1024,
        mimeType = "image/jpeg",
        width = 100,
        height = 100,
        takenAtMs = 1_700_000_000_000 + mediaId,
        dateKey = dateKey,
        dateSource = DateSource.TAKEN,
        utcOffsetSeconds = null,
        bucketId = null,
        bucketName = null,
        formatSafety = formatSafety,
        availability = availability,
        indexedAtMs = 1_700_000_000_000
    )

    fun groupEntity(
        groupId: String,
        day: String = "2026-10-22",
        scopeKey: String = "scope",
        recommendedMediaId: Long? = null,
        confidence: Float? = null
    ) = SimilarGroupEntity(
        groupId = groupId,
        scopeKey = scopeKey,
        day = day,
        revision = 1,
        algorithmVersion = 1,
        recommendedVolumeName = if (recommendedMediaId != null) VOLUME else null,
        recommendedMediaId = recommendedMediaId,
        confidence = confidence,
        createdAtMs = 1L
    )

    fun members(groupId: String, mediaIds: List<Long>): List<SimilarGroupMemberEntity> =
        mediaIds.mapIndexed { position, mediaId ->
            SimilarGroupMemberEntity(groupId = groupId, volumeName = VOLUME, mediaId = mediaId, position = position)
        }

    fun decision(
        mediaId: Long,
        decision: PhotoDecision,
        revision: Int = 1,
        originGroupId: String? = null
    ) = PhotoDecisionEntity(
        volumeName = VOLUME,
        mediaId = mediaId,
        sourceRevision = "gen-$mediaId",
        decision = decision,
        decidedAtMs = 1L,
        decisionRevision = revision,
        originGroupId = originGroupId
    )

    /** A frozen [WorkspaceGroup] with the given photo ids (state PENDING unless overridden). */
    fun workspaceGroup(
        groupId: String,
        mediaIds: List<Long>,
        day: String = "2026-10-22",
        recommendedMediaId: Long? = mediaIds.firstOrNull(),
        confidence: Float? = if (recommendedMediaId != null) 6.0f else null,
        state: WorkspaceGroupState = if (mediaIds.size == 1) WorkspaceGroupState.SINGLE_KEEP else WorkspaceGroupState.PENDING,
        keptMediaIds: Set<Long> = emptySet()
    ) = WorkspaceGroup(
        groupId = groupId,
        day = day,
        photos = mediaIds.map { mediaId ->
            WorkspacePhoto(
                volumeName = VOLUME,
                mediaId = mediaId,
                uri = "content://media/$VOLUME/images/media/$mediaId",
                sourceRevision = "gen-$mediaId",
                dateKey = day
            )
        },
        recommendedMediaId = recommendedMediaId,
        confidence = confidence,
        state = state,
        keptMediaIds = keptMediaIds
    )
}
