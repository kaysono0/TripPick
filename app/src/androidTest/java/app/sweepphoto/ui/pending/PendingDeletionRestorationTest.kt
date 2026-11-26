package app.sweepphoto.ui.pending

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.deletion.*
import app.sweepphoto.ui.theme.SweepPhotoTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

class PendingDeletionRestorationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun uncheckedItemStaysUncheckedAfterRecreation() {
        val restoration = showPage()
        compose.onNodeWithText("删除 2 张").assertIsDisplayed()
        compose.onNodeWithTag("pending_photo_selection_1").performClick()
        assertOneSelected()

        restoration.emulateSavedInstanceStateRestore()

        assertOneSelected()
    }

    @Test
    fun emptySelectionStaysEmptyAfterRecreation() {
        val restoration = showPage()
        compose.onNodeWithTag("pending_photo_selection_1").performClick()
        compose.onNodeWithTag("pending_photo_selection_2").performClick()
        compose.onNodeWithText("恢复 2 张").assertIsEnabled()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("恢复 2 张").assertIsEnabled()
        compose.onNodeWithText("删除 0 张").assertIsDisplayed()
    }

    private fun assertOneSelected() {
        compose.onNodeWithText("删除 1 张").assertIsDisplayed()
        compose.onNodeWithText("恢复 1 张").assertIsEnabled()
    }

    private fun showPage(): StateRestorationTester {
        val controller = PendingPageController()
        return StateRestorationTester(compose).also { restoration ->
            restoration.setContent {
                SweepPhotoTheme {
                    PendingDeletionScreen(controller, discardUndo = {}, onBack = {})
                }
            }
        }
    }

    /** Only reads are permitted: these tests never stage, restore or launch deletion. */
    private class PendingPageController : DeletionController {
        override val activeBatch = MutableStateFlow<ActiveDeletionBatch?>(null)
        override val deletionRevision = MutableStateFlow(0L)
        override suspend fun loadPending(): PendingDeletionPage {
            val items = (1L..2L).map { id ->
                PendingDeletionItem(
                    "external", id, "content://restoration/photo/$id", "2026-11-14",
                    1024L, "revision-$id", FormatSafety.STATIC_VERIFIED
                )
            }
            return PendingDeletionPage(items, 2048L, null)
        }
        override suspend fun recoverInterrupted(): ReconcileResult? = null
        override suspend fun cleanupUnavailablePending() = CleanupResult(0)
        override suspend fun restore(mediaKeys: List<MediaKey>): RestoreResult = error("Unexpected restore")
        override suspend fun prepare(mediaKeys: List<MediaKey>): DeletionPlan = error("Unexpected delete")
        override suspend fun markSystemPending(batchId: String): MarkPendingResult = error("Unexpected delete")
        override suspend fun reconcile(batchId: String, approved: Boolean): ReconcileResult = error("Unexpected delete")
        override suspend fun cancelPrepared(batchId: String): Unit = error("Unexpected delete")
        override suspend fun stageSelection(mediaKeys: List<MediaKey>): StageResult = error("Unexpected stage")
        override suspend fun reviewSelection(mediaKeys: List<MediaKey>): SelectionReview = error("Unexpected review")
        override suspend fun prepareSelection(
            mediaKeys: List<MediaKey>,
            expectedSourceRevisions: Map<MediaKey, String>
        ): DeletionPlan = error("Unexpected delete")
    }
}
