package app.sweepphoto.data.deletion

import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.PhotoDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure D6 prepare/restore rules: the deletion plan must abort (never silently shrink the selection)
 * and only static, still-PENDING, available, unlocked photos may enter a system delete request.
 */
class DeletionPlannerTest {

    @Test
    fun prepareRejectsEmptySelection() {
        val result = prepare(emptyList())

        assertEquals(DeletionError.NoSelection, (result as DeletionPlanner.PrepareEvaluation.Blocked).error)
    }

    @Test
    fun prepareRejectsMoreThanFiftyItems() {
        val keys = (1..51).map { MediaKey(VOLUME, it.toLong()) }
        val facts = keys.associate { it.mediaKey to fact(it.mediaId) }

        val result = DeletionPlanner.evaluatePrepare(keys, facts, emptySet(), permissionLost = false)

        assertEquals(DeletionError.TooMany(51), (result as DeletionPlanner.PrepareEvaluation.Blocked).error)
    }

    @Test
    fun prepareRejectsWhenPermissionIsLost() {
        val keys = listOf(MediaKey(VOLUME, 1))

        val result = DeletionPlanner.evaluatePrepare(keys, facts(1L), emptySet(), permissionLost = true)

        assertEquals(DeletionError.PermissionLost, (result as DeletionPlanner.PrepareEvaluation.Blocked).error)
    }

    @Test
    fun prepareRejectsItemsCoveredByAnActiveBatch() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2))

        val result = DeletionPlanner.evaluatePrepare(keys, facts(1, 2), setOf(mediaKey(2)), permissionLost = false)

        assertEquals(DeletionError.AlreadyInProgress, (result as DeletionPlanner.PrepareEvaluation.Blocked).error)
    }

    @Test
    fun prepareRejectsMissingMediaRows() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2))

        val result = DeletionPlanner.evaluatePrepare(keys, facts(1), emptySet(), permissionLost = false)

        assertEquals(
            DeletionError.SourceChanged(listOf(mediaKey(2))),
            (result as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun protectedHeaderAbortsWholeSelectionAndListsKeys() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2), MediaKey(VOLUME, 3))
        val facts = mapOf(
            mediaKey(1) to fact(1),
            mediaKey(2) to fact(2, formatSafety = FormatSafety.SPECIAL),
            mediaKey(3) to fact(3)
        )

        val result = DeletionPlanner.evaluatePrepare(keys, facts, emptySet(), permissionLost = false)

        assertEquals(
            DeletionError.Protected(listOf(mediaKey(2))),
            (result as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun protectedTakesPrecedenceOverChangedSelection() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2))
        val facts = mapOf(
            mediaKey(1) to fact(1, formatSafety = FormatSafety.SPECIAL),
            mediaKey(2) to fact(2, decision = PhotoDecision.KEEP)
        )

        val result = DeletionPlanner.evaluatePrepare(keys, facts, emptySet(), permissionLost = false)

        assertEquals(
            DeletionError.Protected(listOf(mediaKey(1))),
            (result as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun nonPendingOrUnavailableItemsAbortWithSourceChanged() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2), MediaKey(VOLUME, 3))
        val facts = mapOf(
            mediaKey(1) to fact(1, decision = PhotoDecision.KEEP),
            mediaKey(2) to fact(2, availability = Availability.MISSING),
            mediaKey(3) to fact(3)
        )

        val result = DeletionPlanner.evaluatePrepare(keys, facts, emptySet(), permissionLost = false)

        assertEquals(
            DeletionError.SourceChanged(listOf(mediaKey(1), mediaKey(2))),
            (result as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun stalePendingSourceRevisionAbortsPrepare() {
        // §7.1 M1: the PENDING decision froze sourceRevision "gen-old", the file changed since.
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2))
        val facts = mapOf(
            mediaKey(1) to fact(1, decisionSourceRevision = "gen-old"),
            mediaKey(2) to fact(2)
        )

        val result = DeletionPlanner.evaluatePrepare(keys, facts, emptySet(), permissionLost = false)

        assertEquals(
            DeletionError.SourceChanged(listOf(mediaKey(1))),
            (result as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun prepareKeepsSelectionOrder() {
        val keys = listOf(MediaKey(VOLUME, 3), MediaKey(VOLUME, 1), MediaKey(VOLUME, 2))

        val result = DeletionPlanner.evaluatePrepare(keys, facts(1, 2, 3), emptySet(), permissionLost = false)

        val ready = result as DeletionPlanner.PrepareEvaluation.Ready
        assertEquals(listOf(3L, 1L, 2L), ready.items.map { it.mediaId })
    }

    // ---------------------------------------------------------------- ADR-0009 selection prepare

    @Test
    fun reviewedSourceRevisionSnapshotMatchesPasses() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2))
        val expected = mapOf(keys[0] to "gen-1", keys[1] to "gen-2")

        assertEquals(
            emptyList<String>(),
            DeletionPlanner.sourceRevisionMismatches(keys, facts(1, 2), expected)
        )
        // Empty expected map = no snapshot check (current behavior).
        assertEquals(emptyList<String>(), DeletionPlanner.sourceRevisionMismatches(keys, facts(1, 2), emptyMap()))
    }

    @Test
    fun reviewedSourceRevisionSnapshotMismatchListsChangedAndMissingKeys() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2), MediaKey(VOLUME, 3))
        val expected = mapOf(
            keys[0] to "gen-1",
            keys[1] to "gen-old", // photo changed after review
            keys[2] to "gen-3" // media row disappeared
        )

        // Request order: key2 changed after review, key3 has no current media row (also a mismatch).
        assertEquals(
            listOf(mediaKey(2), mediaKey(3)),
            DeletionPlanner.sourceRevisionMismatches(keys, facts(1, 2), expected)
        )
    }

    @Test
    fun selectionPrepareDoesNotRequirePendingDecisions() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2))
        val facts = mapOf(
            mediaKey(1) to fact(1, decision = PhotoDecision.NONE),
            mediaKey(2) to fact(2, decision = PhotoDecision.KEEP)
        )

        val result = DeletionPlanner.evaluatePrepareSelection(keys, facts, emptySet(), permissionLost = false)

        val ready = result as DeletionPlanner.PrepareEvaluation.Ready
        assertEquals(listOf(1L, 2L), ready.items.map { it.mediaId })
    }

    @Test
    fun selectionPrepareRejectsMissingUnavailableAndProtectedItems() {
        val keys = listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2), MediaKey(VOLUME, 3))
        val facts = mapOf(
            mediaKey(1) to fact(1, decision = PhotoDecision.NONE),
            mediaKey(2) to fact(2, availability = Availability.MISSING),
            mediaKey(3) to fact(3, formatSafety = FormatSafety.SPECIAL)
        )

        val protected = DeletionPlanner.evaluatePrepareSelection(keys, facts, emptySet(), false)
        assertEquals(
            DeletionError.Protected(listOf(mediaKey(3))),
            (protected as DeletionPlanner.PrepareEvaluation.Blocked).error
        )

        val unavailable = DeletionPlanner.evaluatePrepareSelection(
            listOf(MediaKey(VOLUME, 2)), mapOf(mediaKey(2) to fact(2, availability = Availability.MISSING)), emptySet(), false
        )
        assertEquals(
            DeletionError.SourceChanged(listOf(mediaKey(2))),
            (unavailable as DeletionPlanner.PrepareEvaluation.Blocked).error
        )

        val missing = DeletionPlanner.evaluatePrepareSelection(
            listOf(MediaKey(VOLUME, 2)), emptyMap(), emptySet(), false
        )
        assertEquals(
            DeletionError.SourceChanged(listOf(mediaKey(2))),
            (missing as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun selectionPrepareRejectsStagedPendingItemWhoseRevisionChangedAfterStaging() {
        // ADR-0010: the PENDING row froze the staged sourceRevision; a later file change must force a
        // page refresh before this item can be deleted (restore stays possible via evaluateRestore).
        val keys = listOf(MediaKey(VOLUME, 1))
        val facts = mapOf(
            mediaKey(1) to fact(
                1,
                decision = PhotoDecision.PENDING,
                decisionSourceRevision = "gen-old"
            )
        )

        val result = DeletionPlanner.evaluatePrepareSelection(keys, facts, emptySet(), permissionLost = false)

        assertEquals(
            DeletionError.SourceChanged(listOf(mediaKey(1))),
            (result as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun stagingAgainMayRefreshTheStalePendingBaseline() {
        // ADR-0010: a changed photo must block the delete/prepare path until refreshed, but
        // re-staging is that refresh: it may write the current revision as the new staged baseline.
        val keys = listOf(MediaKey(VOLUME, 1))
        val facts = mapOf(
            mediaKey(1) to fact(
                1,
                decision = PhotoDecision.PENDING,
                decisionSourceRevision = "gen-old"
            )
        )

        val result = DeletionPlanner.evaluatePrepareSelection(
            keys, facts, emptySet(), permissionLost = false, allowStaleStagedRefresh = true
        )

        assertEquals(
            listOf(1L),
            (result as DeletionPlanner.PrepareEvaluation.Ready).items.map { it.mediaId }
        )
    }

    @Test
    fun selectionPrepareRejectsEmptyTooManyPermissionAndLock() {
        assertEquals(
            DeletionError.NoSelection,
            (DeletionPlanner.evaluatePrepareSelection(emptyList(), emptyMap(), emptySet(), false)
                as DeletionPlanner.PrepareEvaluation.Blocked).error
        )

        val many = (1..51).map { MediaKey(VOLUME, it.toLong()) }
        assertEquals(
            DeletionError.TooMany(51),
            (DeletionPlanner.evaluatePrepareSelection(many, many.associate { it.mediaKey to fact(it.mediaId) }, emptySet(), false)
                as DeletionPlanner.PrepareEvaluation.Blocked).error
        )

        assertEquals(
            DeletionError.PermissionLost,
            (DeletionPlanner.evaluatePrepareSelection(listOf(MediaKey(VOLUME, 1)), facts(1), emptySet(), true)
                as DeletionPlanner.PrepareEvaluation.Blocked).error
        )

        assertEquals(
            DeletionError.AlreadyInProgress,
            (DeletionPlanner.evaluatePrepareSelection(listOf(MediaKey(VOLUME, 1)), facts(1), setOf(mediaKey(1)), false)
                as DeletionPlanner.PrepareEvaluation.Blocked).error
        )
    }

    @Test
    fun restoreRejectsEmptyAndNonPendingSelections() {
        assertEquals(
            DeletionError.NoSelection,
            (DeletionPlanner.evaluateRestore(emptyList(), emptyMap(), emptySet(), false)
                as DeletionPlanner.RestoreEvaluation.Blocked).error
        )
        assertEquals(
            DeletionError.PermissionLost,
            (DeletionPlanner.evaluateRestore(listOf(MediaKey(VOLUME, 1)), facts(1), emptySet(), true)
                as DeletionPlanner.RestoreEvaluation.Blocked).error
        )
        assertEquals(
            DeletionError.AlreadyInProgress,
            (DeletionPlanner.evaluateRestore(listOf(MediaKey(VOLUME, 1)), facts(1), setOf(mediaKey(1)), false)
                as DeletionPlanner.RestoreEvaluation.Blocked).error
        )
        assertEquals(
            DeletionError.SourceChanged(listOf(mediaKey(1))),
            (DeletionPlanner.evaluateRestore(
                listOf(MediaKey(VOLUME, 1)),
                mapOf(mediaKey(1) to fact(1, decision = PhotoDecision.KEEP)),
                emptySet(),
                false
            ) as DeletionPlanner.RestoreEvaluation.Blocked).error
        )
    }

    @Test
    fun restoreAcceptsStillPendingAvailableItems() {
        val result = DeletionPlanner.evaluateRestore(
            listOf(MediaKey(VOLUME, 1), MediaKey(VOLUME, 2)),
            facts(1, 2),
            emptySet(),
            permissionLost = false
        )

        assertTrue(result is DeletionPlanner.RestoreEvaluation.Ready)
        assertEquals(listOf(1L, 2L), (result as DeletionPlanner.RestoreEvaluation.Ready).items.map { it.mediaId })
    }

    private fun prepare(keys: List<MediaKey>) =
        DeletionPlanner.evaluatePrepare(keys, keys.associate { it.mediaKey to fact(it.mediaId) }, emptySet(), false)

    private fun facts(vararg mediaIds: Long): Map<String, PendingItemFacts> =
        mediaIds.associate { mediaKey(it) to fact(it) }

    private fun fact(
        mediaId: Long,
        decision: PhotoDecision = PhotoDecision.PENDING,
        availability: Availability = Availability.AVAILABLE,
        formatSafety: FormatSafety = FormatSafety.STATIC_VERIFIED,
        decisionSourceRevision: String? = "gen-$mediaId"
    ) = PendingItemFacts(
        volumeName = VOLUME,
        mediaId = mediaId,
        uri = "content://media/$VOLUME/images/media/$mediaId",
        dateKey = "2026-10-22",
        sizeBytes = 1024,
        sourceRevision = "gen-$mediaId",
        decisionSourceRevision = decisionSourceRevision,
        availability = availability,
        decision = decision,
        decisionRevision = 3,
        originGroupId = "g:1",
        headerFormatSafety = formatSafety
    )

    private fun mediaKey(mediaId: Long) = "$VOLUME:$mediaId"

    private companion object {
        const val VOLUME = "external_primary"
    }
}
