package app.sweepphoto.data.deletion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-0009 pure selection rules: auto pick selects deletable, non-recommended photos; a group
 * without a recommendation selects nothing; protected photos are never auto-selected; "保留所有"
 * clears the group. The selection is transient UI state, never a DB write or delete authorisation.
 */
class DeleteSelectionPolicyTest {

    @Test
    fun autoSelectTakesDeletableNonRecommendedPhotos() {
        val group = group(
            photos = listOf("a:1" to true, "a:2" to true, "a:3" to true),
            recommended = "a:1"
        )

        assertEquals(setOf("a:2", "a:3"), DeleteSelectionPolicy.autoSelect(group))
    }

    @Test
    fun protectedOrUnavailablePhotosAreNeverAutoSelected() {
        val group = group(
            photos = listOf("a:1" to true, "a:2" to false, "a:3" to false),
            recommended = "a:1"
        )

        val selected = DeleteSelectionPolicy.autoSelect(group)

        assertTrue("a:2" !in selected)
        assertTrue("a:3" !in selected)
        assertEquals(setOf<String>(), selected)
    }

    @Test
    fun groupWithoutARecommendationSelectsNothing() {
        val group = group(
            photos = listOf("a:1" to true, "a:2" to true),
            recommended = null
        )

        assertEquals(emptySet<String>(), DeleteSelectionPolicy.autoSelect(group))
    }

    @Test
    fun recommendationThatIsNotInThePhotoListStillSelectsNothingButKeepsSafety() {
        // Defensive: a stale recommendation key must never cause an auto-selection of all photos.
        val group = group(photos = listOf("a:1" to true), recommended = "a:999")

        assertEquals(setOf("a:1"), DeleteSelectionPolicy.autoSelect(group))
    }

    @Test
    fun keepAllClearsTheGroupSelection() {
        assertEquals(emptySet<String>(), DeleteSelectionPolicy.keepAll())
    }

    @Test
    fun globalAutoSelectAppliesPerGroupAndSkipsGroupsWithoutRecommendation() {
        val groups = listOf(
            group("g:1", photos = listOf("a:1" to true, "a:2" to true, "a:3" to false), recommended = "a:1"),
            group("g:2", photos = listOf("b:1" to true, "b:2" to true), recommended = null),
            group("g:3", photos = listOf("c:1" to true, "c:2" to true), recommended = "c:1")
        )

        assertEquals(setOf("a:2", "c:2"), DeleteSelectionPolicy.autoSelectAll(groups))
    }

    @Test
    fun globalAutoSelectOnEmptyWorkspaceIsEmpty() {
        assertEquals(emptySet<String>(), DeleteSelectionPolicy.autoSelectAll(emptyList()))
    }

    private fun group(
        groupId: String = "g:1",
        photos: List<Pair<String, Boolean>>,
        recommended: String?
    ) = SelectionGroupFacts(
        groupId = groupId,
        photos = photos.map { (mediaKey, deletable) -> SelectionPhotoFacts(mediaKey, deletable) },
        recommendedMediaKey = recommended
    )
}
