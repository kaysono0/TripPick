package app.sweepphoto.data.deletion

import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity

/**
 * ADR-0010 pending cleanup rules: a PENDING decision is inert when its media row disappeared or is
 * no longer AVAILABLE — it can neither be restored nor deleted from the page, so it would keep the
 * pending count forever. Those entries are turned back into KEEP (restore semantics), never the
 * reverse: available PENDING entries and anything covered by an active deletion batch stay untouched.
 */
internal object PendingCleanupRules {

    /**
     * Returns the PENDING decisions to convert back to KEEP.
     *
     * @param pending all PENDING `photo_decisions` rows
     * @param mediaByKey current media rows by `volume:mediaId` (may contain MISSING rows)
     * @param lockedKeys media keys covered by an active SYSTEM_PENDING/RECONCILING deletion batch
     */
    fun selectUnavailable(
        pending: List<PhotoDecisionEntity>,
        mediaByKey: Map<String, MediaItemEntity>,
        lockedKeys: Set<String>
    ): List<PhotoDecisionEntity> = pending.filter { decision ->
        if (decision.decision != PhotoDecision.PENDING) return@filter false
        val key = mediaKeyOf(decision.volumeName, decision.mediaId)
        if (key in lockedKeys) return@filter false
        val media = mediaByKey[key]
        media == null || media.availability != Availability.AVAILABLE
    }

    fun mediaKeyOf(volumeName: String, mediaId: Long): String = "$volumeName:$mediaId"
}
