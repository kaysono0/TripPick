package app.sweepphoto.data.deletion

import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ADR-0010 pending cleanup rules: PENDING entries whose media row disappeared or is no longer
 * AVAILABLE are turned back into KEEP; available PENDING and active-batch-locked items stay untouched.
 */
class PendingCleanupRulesTest {

    @Test
    fun permissionRestrictedPendingItemIsSelectedForRestoreToKeep() {
        val selected = PendingCleanupRules.selectUnavailable(
            listOf(decision(1L)),
            mediaByKey = mapOf(key(1L) to item(1L, availability = Availability.INACCESSIBLE)),
            lockedKeys = emptySet()
        )

        assertEquals(listOf(1L), selected.map { it.mediaId })
    }

    @Test
    fun availablePendingItemIsUntouched() {
        val pending = listOf(decision(1L))

        val selected = PendingCleanupRules.selectUnavailable(
            pending,
            mediaByKey = mapOf(key(1L) to item(1L)),
            lockedKeys = emptySet()
        )

        assertEquals(emptyList<PhotoDecisionEntity>(), selected)
    }

    @Test
    fun pendingItemWithMissingMediaRowIsSelected() {
        val selected = PendingCleanupRules.selectUnavailable(
            listOf(decision(1L)),
            mediaByKey = emptyMap(),
            lockedKeys = emptySet()
        )

        assertEquals(listOf(1L), selected.map { it.mediaId })
    }

    @Test
    fun pendingItemWithUnavailableMediaIsSelected() {
        val selected = PendingCleanupRules.selectUnavailable(
            listOf(decision(1L)),
            mediaByKey = mapOf(key(1L) to item(1L, availability = Availability.MISSING)),
            lockedKeys = emptySet()
        )

        assertEquals(listOf(1L), selected.map { it.mediaId })
    }

    @Test
    fun itemsLockedByAnActiveBatchAreNotSelected() {
        val selected = PendingCleanupRules.selectUnavailable(
            listOf(decision(1L)),
            mediaByKey = mapOf(key(1L) to item(1L, availability = Availability.MISSING)),
            lockedKeys = setOf(key(1L))
        )

        assertEquals(emptyList<PhotoDecisionEntity>(), selected)
    }

    @Test
    fun nonPendingDecisionsAreIgnored() {
        val selected = PendingCleanupRules.selectUnavailable(
            listOf(
                decision(1L, decision = PhotoDecision.KEEP),
                decision(2L, decision = PhotoDecision.PENDING)
            ),
            mediaByKey = emptyMap(),
            lockedKeys = emptySet()
        )

        assertEquals(listOf(2L), selected.map { it.mediaId })
    }

    private fun decision(
        mediaId: Long,
        decision: PhotoDecision = PhotoDecision.PENDING,
        revision: Int = 2
    ) = PhotoDecisionEntity(
        volumeName = VOLUME,
        mediaId = mediaId,
        sourceRevision = "gen-$mediaId",
        decision = decision,
        decidedAtMs = 1L,
        decisionRevision = revision,
        originGroupId = null
    )

    private fun item(mediaId: Long, availability: Availability = Availability.AVAILABLE) = MediaItemEntity(
        volumeName = VOLUME,
        mediaId = mediaId,
        uri = "content://media/$VOLUME/images/media/$mediaId",
        providerVersion = "prov",
        generationModified = "gen-$mediaId",
        sizeBytes = 1024,
        mimeType = "image/jpeg",
        width = 100,
        height = 100,
        takenAtMs = 1_700_000_000_000 + mediaId,
        dateKey = "2026-10-22",
        dateSource = DateSource.TAKEN,
        utcOffsetSeconds = null,
        bucketId = null,
        bucketName = null,
        formatSafety = FormatSafety.STATIC_VERIFIED,
        availability = availability,
        indexedAtMs = 1L
    )

    private fun key(mediaId: Long) = "$VOLUME:$mediaId"

    private companion object {
        const val VOLUME = "external_primary"
    }
}
