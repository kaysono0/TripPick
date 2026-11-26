package app.sweepphoto.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Home cover showcase (SWP-001-20261026-29): group-winner priority, cached NIMA order, pending
 * photos excluded, screenshot/odd-aspect/small images filtered, per-day cap, recent-photo fallback.
 */
class HomeShowcasePolicyTest {

    @Test
    fun cachedAestheticCandidatesComeFirstInScoreOrder() {
        val candidates = listOf(
            candidate("a:1", "uri-1", "2026-10-20", 8.4f),
            candidate("a:2", "uri-2", "2026-10-21", 8.1f),
            candidate("a:3", "uri-3", "2026-10-22", 7.9f)
        )

        assertEquals(
            listOf("uri-1", "uri-2", "uri-3"),
            HomeShowcasePolicy.pick(candidates, emptySet(), emptyList())
        )
    }

    @Test
    fun groupWinnersOutrankHigherScoredLoosePhotos() {
        val candidates = listOf(
            candidate("a:1", "uri-1", "2026-10-20", 8.9f),
            candidate("a:2", "uri-2", "2026-10-21", 5.0f, groupWinner = true),
            candidate("a:3", "uri-3", "2026-10-22", 8.5f)
        )

        assertEquals(
            listOf("uri-2", "uri-1", "uri-3"),
            HomeShowcasePolicy.pick(candidates, emptySet(), emptyList())
        )
    }

    @Test
    fun pendingPhotosAreNeverShownOnTheHomeCover() {
        val candidates = listOf(
            candidate("a:1", "uri-1", "2026-10-20", 8.4f),
            candidate("a:2", "uri-2", "2026-10-21", 8.1f)
        )

        assertEquals(
            listOf("uri-2"),
            HomeShowcasePolicy.pick(candidates, setOf("a:1"), emptyList())
        )
    }

    @Test
    fun screenshotsUnknownOriginExtremesAndTinyImagesAreSkipped() {
        val candidates = listOf(
            candidate("a:1", "screenshot", "2026-10-20", 9.0f, bucketName = "Screenshots"),
            candidate("a:2", "root-shot", "2026-10-21", 8.9f, bucketName = null, height = 2700, width = 1220),
            candidate("a:3", "tiny", "2026-10-22", 8.8f, width = 600, height = 400),
            candidate("a:4", "photo", "2026-10-23", 8.0f)
        )

        assertEquals(
            listOf("photo"),
            HomeShowcasePolicy.pick(candidates, emptySet(), emptyList())
        )
    }

    @Test
    fun tallCopiesFromKnownPhotoBucketsStayEligible() {
        // Copies/edits of real photos can be 1808x4000 (0.452); they are still good cover photos.
        val tallCopy = candidate(
            "a:1", "tall-copy", "2026-10-20", 8.0f,
            bucketName = "SweepPhotoDisposable", width = 1808, height = 4000
        )

        assertEquals(
            listOf("tall-copy"),
            HomeShowcasePolicy.pick(listOf(tallCopy), emptySet(), emptyList())
        )
    }

    @Test
    fun atMostTwoPicksPerDayKeepTheRotationVaried() {
        val candidates = listOf(
            candidate("a:1", "uri-1", "2026-10-20", 8.4f),
            candidate("a:2", "uri-2", "2026-10-20", 8.3f),
            candidate("a:3", "uri-3", "2026-10-20", 8.2f),
            candidate("a:4", "uri-4", "2026-10-21", 8.1f)
        )

        assertEquals(
            listOf("uri-1", "uri-2", "uri-4"),
            HomeShowcasePolicy.pick(candidates, emptySet(), emptyList())
        )
    }

    @Test
    fun coldCacheFallsBackToRecentPhotosWithoutDuplicates() {
        val candidates = listOf(candidate("a:1", "uri-1", "2026-10-20", 8.4f))

        assertEquals(
            listOf("uri-1", "recent-1", "recent-2"),
            HomeShowcasePolicy.pick(
                candidates,
                emptySet(),
                fallbackUris = listOf("uri-1", "recent-1", "recent-2")
            )
        )
    }

    @Test
    fun picksStopAtTheRequestedMaximum() {
        val candidates = (1..12).map { index ->
            candidate("a:$index", "uri-$index", "2026-10-2${index % 10}", 9f - index * 0.1f)
        }

        assertEquals(
            HomeShowcasePolicy.MAX_PICKS,
            HomeShowcasePolicy.pick(candidates, emptySet(), emptyList()).size
        )
        assertEquals(2, HomeShowcasePolicy.pick(candidates, emptySet(), emptyList(), maxPicks = 2).size)
    }


    @Test
    fun dailyRotationIsStableWithinADayAndUsesTheSameSet() {
        val picks = listOf("a", "b", "c", "d", "e")

        val monday = HomeShowcasePolicy.rotateForDay(picks, dayKey = "2026-10-26", scopeKey = "range:x..y")
        val mondayAgain = HomeShowcasePolicy.rotateForDay(picks, dayKey = "2026-10-26", scopeKey = "range:x..y")

        assertEquals(monday, mondayAgain)
        assertEquals(picks.toSet(), monday.toSet())
        assertEquals(picks.size, monday.size)
    }

    @Test
    fun dailyRotationTurnsTheOrderOnAnotherDay() {
        val picks = listOf("a", "b", "c", "d", "e", "f", "g", "h")
        val orders = (1..7).map { day ->
            HomeShowcasePolicy.rotateForDay(picks, dayKey = "2026-11-0$day", scopeKey = "range:x..y")
        }

        // At least two different starting photos across a week; all rotations keep the same set.
        assertTrue(orders.map { it.first() }.toSet().size >= 2)
        orders.forEach { assertEquals(picks.toSet(), it.toSet()) }
    }

    @Test
    fun singlePickIsNotRotated() {
        assertEquals(listOf("only"), HomeShowcasePolicy.rotateForDay(listOf("only"), "2026-10-26", "s"))
    }

    private fun candidate(
        mediaKey: String,
        uri: String,
        dateKey: String,
        score: Float,
        bucketName: String? = "Camera",
        width: Int = 4000,
        height: Int = 3000,
        groupWinner: Boolean = false
    ) = HomeShowcaseCandidate(
        mediaKey = mediaKey,
        uri = uri,
        dateKey = dateKey,
        score = score,
        bucketName = bucketName,
        width = width,
        height = height,
        groupWinner = groupWinner
    )
}
