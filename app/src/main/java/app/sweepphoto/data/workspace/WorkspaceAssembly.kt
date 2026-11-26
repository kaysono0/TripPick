package app.sweepphoto.data.workspace

import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.SimilarGroupEntity
import app.sweepphoto.data.db.SimilarGroupMemberEntity

/**
 * Pure mapping from persisted analysis rows to the frozen [WorkspaceGroup] model plus the
 * N/K/T/M/S/P counters (D5_HANDOFF §3/§4, INTERACTION_SPEC §1.1).
 *
 * Group state is derived from `photo_decisions` so it survives a process restart: a group counts
 * as SAVED when at least one of its members carries a KEEP row written by that group's save.
 * Single-photo groups are SINGLE_KEEP and never enter N/K/T.
 */
internal object WorkspaceAssembly {

    /** Newest capture day first; stable within a day by groupId (derived from stable media keys). */
    private val groupOrder: Comparator<WorkspaceGroup> =
        compareByDescending<WorkspaceGroup> { it.day }.thenBy { it.groupId }

    fun buildGroups(
        groups: List<SimilarGroupEntity>,
        members: List<SimilarGroupMemberEntity>,
        itemsByMediaKey: Map<String, MediaItemEntity>,
        decisionsByMediaKey: Map<String, PhotoDecisionEntity>
    ): List<WorkspaceGroup> {
        val membersByGroup = members.groupBy { it.groupId }
        val built = ArrayList<WorkspaceGroup>(groups.size)
        for (group in groups) {
            val rows = membersByGroup[group.groupId].orEmpty().sortedBy { it.position }
            val photos = rows.mapNotNull { row ->
                // D6 M2: a verified-deleted member is MISSING and must not resurrect ghost groups.
                val mediaKey = WorkspaceKeys.mediaKey(row.volumeName, row.mediaId)
                val item = itemsByMediaKey[mediaKey]
                    ?.takeIf { it.availability == Availability.AVAILABLE }
                    ?: return@mapNotNull null
                // ADR-0010: a staged-for-deletion photo (PENDING) disappears from the similar
                // preview immediately; restoring it (KEEP) brings it back on the next reload.
                if (decisionsByMediaKey[mediaKey]?.decision == PhotoDecision.PENDING) {
                    return@mapNotNull null
                }
                WorkspacePhoto(
                    volumeName = item.volumeName,
                    mediaId = item.mediaId,
                    uri = item.uri,
                    sourceRevision = WorkspaceKeys.sourceRevision(item),
                    dateKey = item.dateKey
                )
            }
            if (photos.isEmpty()) continue
            val kept = keptMediaIds(group.groupId, photos, decisionsByMediaKey)
            val state = when {
                photos.size == 1 -> WorkspaceGroupState.SINGLE_KEEP
                kept.isNotEmpty() -> WorkspaceGroupState.SAVED
                else -> WorkspaceGroupState.PENDING
            }
            val multi = photos.size > 1
            built += WorkspaceGroup(
                groupId = group.groupId,
                // Cross-day groups appear once, under their newest capture day.
                day = photos.maxOf { it.dateKey },
                photos = photos,
                recommendedMediaId = if (multi) {
                    group.recommendedMediaId?.takeIf { id -> photos.any { it.mediaId == id } }
                } else {
                    null
                },
                confidence = if (multi && group.recommendedMediaId != null) group.confidence else null,
                state = state,
                keptMediaIds = kept
            )
        }
        return built.sortedWith(groupOrder)
    }

    private fun keptMediaIds(
        groupId: String,
        photos: List<WorkspacePhoto>,
        decisionsByMediaKey: Map<String, PhotoDecisionEntity>
    ): Set<Long> = photos.mapNotNull { photo ->
        val decision = decisionsByMediaKey[photo.mediaKey] ?: return@mapNotNull null
        if (decision.decision == PhotoDecision.KEEP && decision.originGroupId == groupId) {
            photo.mediaId
        } else {
            null
        }
    }.toSet()

    /**
     * N = K + R; K excludes groups with a draft (they are touched, so they move to R/T); P and S
     * never enter N. T is the draft size: while editing an already-saved group it can exceed R,
     * because that group is no longer pending but still dirty.
     */
    fun counts(
        groups: List<WorkspaceGroup>,
        draft: Map<String, Set<Long>>,
        analyzingGroups: Int,
        pendingDeletionPhotos: Int = 0
    ): WorkspaceCounts {
        val multi = groups.filter { it.photos.size > 1 }
        val pending = multi.filter { it.state == WorkspaceGroupState.PENDING }
        val autoPickable = pending.count { it.recommendedMediaId != null && it.groupId !in draft }
        return WorkspaceCounts(
            pendingGroups = pending.size,
            autoPickableGroups = autoPickable,
            manualPendingGroups = pending.size - autoPickable,
            touchedGroups = draft.size,
            analyzingGroups = analyzingGroups,
            savedGroups = multi.count { it.state == WorkspaceGroupState.SAVED },
            singleKeepGroups = groups.count { it.photos.size == 1 },
            pendingDeletionPhotos = pendingDeletionPhotos
        )
    }
}
