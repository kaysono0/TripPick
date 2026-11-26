package app.sweepphoto.data.workspace

import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.PhotoDecision

/** Fresh persisted facts about one group member at save time, plus the snapshot the draft saw. */
internal data class SaveMemberFacts(
    val volumeName: String,
    val mediaId: Long,
    /** Current source revision read inside the save transaction. */
    val sourceRevision: String,
    /** D6 M2: false when the source row is MISSING/unavailable; the save must reject it. */
    val available: Boolean = true,
    val formatSafety: FormatSafety,
    /** Current decision, NONE when no row exists. */
    val decision: PhotoDecision,
    /** 0 when no decision row exists. */
    val decisionRevision: Int,
    val originGroupId: String?,
    /** `PhotoRef.sourceRevision` captured when the draft was created. */
    val expectedSourceRevision: String,
    /** `decisionRevision` captured when the draft was created (0 when no row existed). */
    val expectedDecisionRevision: Int
)

internal data class SaveGroupFacts(
    val groupId: String,
    val members: List<SaveMemberFacts>,
    val keptMediaIds: Set<Long>
)

internal data class PlannedDecisionWrite(
    val volumeName: String,
    val mediaId: Long,
    val sourceRevision: String,
    val decision: PhotoDecision,
    val decisionRevision: Int,
    val originGroupId: String
)

/** Exact pre-save row state, used by undo to restore KEEP/PENDING/NONE + revision. */
internal data class PriorDecisionState(
    val volumeName: String,
    val mediaId: Long,
    /** null = no row existed before the save. */
    val decision: PhotoDecision?,
    val sourceRevision: String?,
    val decisionRevision: Int,
    val originGroupId: String?
)

internal sealed interface SavePlan {
    data class Rejected(val error: SaveError) : SavePlan

    data class Ready(
        val writes: List<PlannedDecisionWrite>,
        val prior: List<PriorDecisionState>,
        val keptCount: Int,
        val pendingCount: Int
    ) : SavePlan
}

/**
 * Atomic save planning + validation (D5_HANDOFF §5). Pure so every rejection path is unit-tested
 * without Room/MediaStore; the repository only supplies freshly-read facts inside the transaction
 * and applies [SavePlan.Ready.writes] (or nothing at all).
 *
 * Rules:
 * 1. only touched groups are passed in; each must keep at least one photo of the group;
 * 2. permission epoch must be unchanged;
 * 3. every member's sourceRevision must still equal the snapshot;
 * 4. every member's decisionRevision must still equal the snapshot (no silent overwrite);
 * 5. kept members become KEEP; other members become the in-app PENDING mark **only** when their
 *    format is STATIC_VERIFIED — protected/unknown formats never become pending deletion.
 */
internal object SavePlanner {

    fun plan(
        permissionUnchanged: Boolean,
        groups: List<SaveGroupFacts>,
        lockedMediaKeys: Set<String> = emptySet()
    ): SavePlan {
        if (groups.isEmpty()) return SavePlan.Rejected(SaveError.EmptyKeep(emptyList()))

        val emptyKeepGroups = groups.filter { it.keptMediaIds.isEmpty() }.map { it.groupId }
        if (emptyKeepGroups.isNotEmpty()) return SavePlan.Rejected(SaveError.EmptyKeep(emptyKeepGroups))

        val invalidSelection = groups.filter { group ->
            val memberIds = group.members.map { it.mediaId }.toSet()
            group.keptMediaIds.any { it !in memberIds }
        }.map { it.groupId }
        if (invalidSelection.isNotEmpty()) return SavePlan.Rejected(SaveError.EmptyKeep(invalidSelection))

        if (!permissionUnchanged) return SavePlan.Rejected(SaveError.PermissionChanged)

        // D6 deletion lock: while a batch is SYSTEM_PENDING/RECONCILING the affected photos must
        // not be edited/restored. The UI also disables editing, but the save plan is authoritative.
        val locked = groups.asSequence()
            .flatMap { group -> group.members.asSequence() }
            .map { member -> WorkspaceKeys.mediaKey(member.volumeName, member.mediaId) }
            .filter { it in lockedMediaKeys }
            .distinct()
            .toList()
        if (locked.isNotEmpty()) return SavePlan.Rejected(SaveError.DeletionInProgress(locked))

        val sourceChanged = groups.asSequence()
            .flatMap { group -> group.members.asSequence() }
            .filter { !it.available || it.sourceRevision != it.expectedSourceRevision }
            .map { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
            .distinct()
            .toList()
        if (sourceChanged.isNotEmpty()) return SavePlan.Rejected(SaveError.SourceChanged(sourceChanged))

        val conflicts = groups.asSequence()
            .flatMap { group -> group.members.asSequence() }
            .filter { it.decisionRevision != it.expectedDecisionRevision }
            .map { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
            .distinct()
            .toList()
        if (conflicts.isNotEmpty()) return SavePlan.Rejected(SaveError.Conflict(conflicts))

        val writes = ArrayList<PlannedDecisionWrite>()
        var keptCount = 0
        var pendingCount = 0
        for (group in groups) {
            for (member in group.members) {
                val kept = member.mediaId in group.keptMediaIds
                when {
                    kept -> {
                        writes += member.write(PhotoDecision.KEEP, group.groupId)
                        keptCount++
                    }
                    member.formatSafety == FormatSafety.STATIC_VERIFIED -> {
                        writes += member.write(PhotoDecision.PENDING, group.groupId)
                        pendingCount++
                    }
                    // Protected/unknown format: never marked for deletion. The decision stays as
                    // it was, so an in-app pending mark can never be created for it.
                }
            }
        }

        val prior = groups.asSequence()
            .flatMap { group -> group.members.asSequence() }
            .distinctBy { WorkspaceKeys.mediaKey(it.volumeName, it.mediaId) }
            .map { member ->
                PriorDecisionState(
                    volumeName = member.volumeName,
                    mediaId = member.mediaId,
                    decision = member.decision.takeUnless { member.decisionRevision == 0 },
                    sourceRevision = member.sourceRevision,
                    decisionRevision = member.decisionRevision,
                    originGroupId = member.originGroupId
                )
            }
            .toList()

        return SavePlan.Ready(
            writes = writes,
            prior = prior,
            keptCount = keptCount,
            pendingCount = pendingCount
        )
    }

    private fun SaveMemberFacts.write(decision: PhotoDecision, groupId: String) = PlannedDecisionWrite(
        volumeName = volumeName,
        mediaId = mediaId,
        sourceRevision = sourceRevision,
        decision = decision,
        decisionRevision = decisionRevision + 1,
        originGroupId = groupId
    )
}
