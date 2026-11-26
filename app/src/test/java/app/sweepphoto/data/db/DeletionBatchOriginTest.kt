package app.sweepphoto.data.db

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ADR-0009 batch-origin wiring: the enum/converter round-trips and pre-v3/legacy batches default to
 * [DeletionBatchOrigin.LEGACY_PENDING] so the D6 `markSystemPending` revalidation keeps its old
 * contract unless a batch was created by the delete-first selection path.
 */
class DeletionBatchOriginTest {

    private val converters = SweepPhotoConverters()

    @Test
    fun everyOriginRoundTripsThroughItsConverter() {
        DeletionBatchOrigin.values().forEach { origin ->
            val stored = converters.deletionBatchOriginToString(origin)
            assertEquals(origin.name, stored)
            assertEquals(origin, converters.stringToDeletionBatchOrigin(stored))
        }
    }

    @Test
    fun batchesWithoutAnExplicitOriginDefaultToLegacyPending() {
        val batch = DeletionBatchEntity(
            batchId = "batch-1",
            state = DeletionBatchState.PREPARED,
            createdAtMs = 1L,
            updatedAtMs = 1L,
            permissionEpoch = 2,
            totalCount = 0,
            deletedCount = 0,
            remainedCount = 0,
            unverifiedCount = 0,
            cancelled = false
        )

        assertEquals(DeletionBatchOrigin.LEGACY_PENDING, batch.origin)
    }

    @Test
    fun selectionOriginCanBeSetExplicitly() {
        val batch = DeletionBatchEntity(
            batchId = "batch-2",
            state = DeletionBatchState.PREPARED,
            origin = DeletionBatchOrigin.SELECTION,
            createdAtMs = 1L,
            updatedAtMs = 1L,
            permissionEpoch = 2,
            totalCount = 0,
            deletedCount = 0,
            remainedCount = 0,
            unverifiedCount = 0,
            cancelled = false
        )

        assertEquals(DeletionBatchOrigin.SELECTION, batch.origin)
        assertEquals("SELECTION", converters.deletionBatchOriginToString(batch.origin))
    }
}
