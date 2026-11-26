package app.sweepphoto.data.workspace

import app.sweepphoto.data.db.MediaItemEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressivePreviewTest {

    @Test
    fun returnsMultiPhotoGroupsNewestDayFirstWithRecommendation() {
        val analysed = mapOf(
            key(1) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 5.0),
            key(2) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 6.0),
            key(3) to AnalysedPhoto(floatArrayOf(0f, 1f, 0f), 7.0),
            key(4) to AnalysedPhoto(floatArrayOf(0f, 1f, 0f), 6.5)
        )
        val items = mapOf(
            key(1) to item(1, "2026-10-01"),
            key(2) to item(2, "2026-10-01"),
            key(3) to item(3, "2026-10-05"),
            key(4) to item(4, "2026-10-05")
        )

        val groups = ProgressivePreview.buildGroups(analysed, items, emptySet(), threshold = 0.60f)

        assertEquals(2, groups.size)
        // Newest capture day first, exactly like the persisted group assembly.
        assertEquals("2026-10-05", groups[0].day)
        assertEquals(listOf(3L, 4L), groups[0].photos.map { it.mediaId })
        assertEquals(3L, groups[0].recommendedMediaId)
        assertEquals(7.0f, groups[0].confidence)
        assertEquals(WorkspaceGroupState.PENDING, groups[0].state)
        assertEquals("2026-10-01", groups[1].day)
        assertEquals(listOf(1L, 2L), groups[1].photos.map { it.mediaId })
        assertEquals(2L, groups[1].recommendedMediaId)
        // Group id stays the complete-link id, so the last preview matches the persisted grouping.
        assertEquals("g:${key(3)},${key(4)}", groups[0].groupId)
    }

    @Test
    fun hidesSinglePhotoGroups() {
        val analysed = mapOf(
            key(1) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 5.0),
            key(2) to AnalysedPhoto(floatArrayOf(0f, 1f, 0f), 6.0),
            key(3) to AnalysedPhoto(floatArrayOf(0f, 0f, 1f), 7.0)
        )
        val items = analysed.keys.associateWith { item(it.substringAfterLast(':').toLong()) }

        assertTrue(ProgressivePreview.buildGroups(analysed, items, emptySet(), 0.60f).isEmpty())
        // Fewer than two analysed photos can never form a preview group.
        assertTrue(
            ProgressivePreview.buildGroups(
                analysed.entries.take(1).associate { it.key to it.value },
                items,
                emptySet(),
                0.60f
            ).isEmpty()
        )
    }

    @Test
    fun pendingMemberLeavesPreviewWithoutSplittingTheGroupId() {
        val analysed = mapOf(
            key(1) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 7.0),
            key(2) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 6.0),
            key(3) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 5.0)
        )
        val items = analysed.keys.associateWith { item(it.substringAfterLast(':').toLong()) }

        val withPending = ProgressivePreview.buildGroups(
            analysed = analysed,
            itemsByKey = items,
            pendingKeys = setOf(key(3)),
            threshold = 0.60f
        )

        assertEquals(1, withPending.size)
        assertEquals(listOf(1L, 2L), withPending.single().photos.map { it.mediaId })
        assertEquals(1L, withPending.single().recommendedMediaId)
        // The id still covers the staged member: the persisted grouping keeps the full membership.
        assertEquals("g:${key(1)},${key(2)},${key(3)}", withPending.single().groupId)
    }

    @Test
    fun hidesGroupWhenPendingMemberLeavesLessThanTwoVisiblePhotos() {
        val analysed = mapOf(
            key(1) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 7.0),
            key(2) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 6.0)
        )
        val items = analysed.keys.associateWith { item(it.substringAfterLast(':').toLong()) }

        assertTrue(
            ProgressivePreview.buildGroups(analysed, items, pendingKeys = setOf(key(2)), threshold = 0.60f)
                .isEmpty()
        )
    }

    @Test
    fun recommendationTieBreaksByStableMediaKey() {
        val analysed = mapOf(
            key(1) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 6.0),
            key(2) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 6.0)
        )
        val items = analysed.keys.associateWith { item(it.substringAfterLast(':').toLong()) }

        val group = ProgressivePreview.buildGroups(analysed, items, emptySet(), 0.60f).single()

        // Same NIMA mean: the lexicographically smaller media key wins, same as the persisted path.
        assertEquals(1L, group.recommendedMediaId)
    }

    @Test
    fun stagedRecommendedMemberIsNotShownAsRecommendation() {
        val analysed = mapOf(
            key(1) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 5.0),
            key(2) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 9.0),
            key(3) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 4.0)
        )
        val items = analysed.keys.associateWith { item(it.substringAfterLast(':').toLong()) }

        val group = ProgressivePreview.buildGroups(analysed, items, setOf(key(2)), 0.60f).single()

        assertEquals(listOf(1L, 3L), group.photos.map { it.mediaId })
        assertNull(group.recommendedMediaId)
    }

    // ------------------------------------------------------------------ publish cadence

    @Test
    fun firstPublishWaitsForTwoAnalysedPhotos() {
        assertTrue(!ProgressivePublishPolicy.isDue(analysedCount = 1, nextAt = 2, disabled = false))
        assertTrue(ProgressivePublishPolicy.isDue(analysedCount = 2, nextAt = 2, disabled = false))
        assertTrue(!ProgressivePublishPolicy.isDue(analysedCount = 50, nextAt = 2, disabled = true))
    }

    @Test
    fun gapGrowsWithTheAnalysedCountWhenTheCostIsNegligible() {
        // 315 photos / 42 s analysis; a cheap publish keeps the ratio rule in charge.
        val gap = ProgressivePublishPolicy.nextGap(
            analysedCount = 100,
            costMs = 20,
            expectedTotalCount = 315,
            expectedTotalMs = 42_000
        )
        assertEquals(50, gap) // analysedCount / 2
        assertEquals(
            3,
            ProgressivePublishPolicy.nextGap(
                analysedCount = 2,
                costMs = 5,
                expectedTotalCount = 315,
                expectedTotalMs = 42_000
            )
        )
    }

    @Test
    fun expensivePublishStretchesTheGapByTheMeasuredCost() {
        // 200 ms publish for a 42 s run: budget gap = 200 * 315 / (0.08 * 42000) = 18 photos.
        val gap = ProgressivePublishPolicy.nextGap(
            analysedCount = 20,
            costMs = 200,
            expectedTotalCount = 315,
            expectedTotalMs = 42_000
        )
        assertEquals(18, gap)
    }

    @Test
    fun tooExpensivePublishStopsProgressivePublishingForTheRun() {
        // Single-publish cap for a 42 s run is min(2500, max(800, 2100)) = 2100 ms.
        assertNull(
            ProgressivePublishPolicy.nextGap(
                analysedCount = 300,
                costMs = 2_400,
                expectedTotalCount = 315,
                expectedTotalMs = 42_000
            )
        )
        // Very long runs still cap a single regroup at 2.5 s.
        assertNull(
            ProgressivePublishPolicy.nextGap(
                analysedCount = 1_500,
                costMs = 2_600,
                expectedTotalCount = 3_589,
                expectedTotalMs = 480_000
            )
        )
        assertEquals(
            1_500 / 2,
            ProgressivePublishPolicy.nextGap(
                analysedCount = 1_500,
                costMs = 2_000,
                expectedTotalCount = 3_589,
                expectedTotalMs = 480_000
            )
        )
    }

    @Test
    fun mappingAlreadyComputedGroupingMatchesTheProgressiveInput() {
        val analysed = mapOf(
            key(1) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 5.0),
            key(2) to AnalysedPhoto(floatArrayOf(1f, 0f, 0f), 6.0),
            key(3) to AnalysedPhoto(floatArrayOf(0f, 1f, 0f), 7.0)
        )
        val items = analysed.keys.associateWith { item(it.substringAfterLast(':').toLong()) }
        val records = listOf(
            app.sweepphoto.analysis.SimilarGroup("g:a", listOf(key(1), key(2))),
            app.sweepphoto.analysis.SimilarGroup("g:b", listOf(key(3)))
        )

        val fromRecords = ProgressivePreview.fromRecords(records, analysed, items, emptySet())

        assertEquals(1, fromRecords.size)
        assertEquals(listOf(1L, 2L), fromRecords[0].photos.map { it.mediaId })
        assertEquals("g:a", fromRecords[0].groupId)
        // Single-photo groups never reach the grid, same rule as the progressive builder.
        assertEquals(
            ProgressivePreview.buildGroups(
                analysed.entries.take(2).associate { it.key to it.value }, items, emptySet(), 0.60f
            ).single().photos
                .map { it.mediaId },
            fromRecords.single().photos.map { it.mediaId }
        )
    }

    @Test
    fun armsFromTheCachedPrefixNotOnlyFromTheDecodeTail() {
        // Re-entered, fully cached 250-photo scope: no decode tail, but 250 photos can be grouped
        // immediately (the case that used to show a spinner until the eye pass finished).
        assertTrue(ProgressivePublishPolicy.shouldArm(250, analysedCount = 250, pendingCount = 0))
        // 12 photos, 10 already cached: the analysable set clears the minimum, so publish at once.
        assertTrue(ProgressivePublishPolicy.shouldArm(12, analysedCount = 10, pendingCount = 2))
        // A tiny scope stays on the exact final grouping only.
        assertFalse(ProgressivePublishPolicy.shouldArm(4, analysedCount = 4, pendingCount = 0))
        // A short tail inside a big scope still skips repeated regrouping.
        assertFalse(ProgressivePublishPolicy.shouldArm(250, analysedCount = 0, pendingCount = 40))
    }

    private fun key(mediaId: Long): String = "${WorkspaceFixtures.VOLUME}:$mediaId"

    private fun item(mediaId: Long, dateKey: String = "2026-10-22"): MediaItemEntity =
        WorkspaceFixtures.item(mediaId = mediaId, dateKey = dateKey)
}
