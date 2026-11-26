package app.sweepphoto.ui.pending

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.deletion.*
import app.sweepphoto.ui.theme.SweepPhotoTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PendingReviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun previewAndBackPreserveSelection() {
        val controller = ReadOnlyController()
        compose.setContent {
            SweepPhotoTheme { PendingDeletionScreen(controller, discardUndo = {}, onBack = {}) }
        }
        compose.onNodeWithText("删除 2 张").assertIsDisplayed()
        compose.onNodeWithTag("pending_photo_selection_1").performClick()
        compose.onNodeWithText("删除 1 张").assertIsDisplayed()
        compose.onNodeWithText("恢复 1 张").assertIsEnabled()
        compose.onNodeWithTag("pending_photo_body_1").performClick()
        compose.onNodeWithText("照片预览").assertIsDisplayed()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        compose.onNodeWithTag("pending_preview_thumbnail_2").performClick()
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("删除 1 张").assertIsDisplayed()
        compose.onNodeWithText("恢复 1 张").assertIsEnabled()
        compose.runOnIdle { assertEquals(0, controller.mutations) }
    }

    private class ReadOnlyController : DeletionController {
        override val activeBatch = MutableStateFlow<ActiveDeletionBatch?>(null)
        override val deletionRevision = MutableStateFlow(0L)
        var mutations = 0
        private fun forbidden(): Nothing { mutations++; error("Unexpected mutation") }
        override suspend fun loadPending(): PendingDeletionPage {
            val items = (1L..2L).map { id ->
                PendingDeletionItem("external", id, "content://review/photo/$id", "2026-11-14",
                    1024L, "revision-$id", FormatSafety.STATIC_VERIFIED)
            }
            return PendingDeletionPage(items, 2048L, null)
        }
        override suspend fun recoverInterrupted(): ReconcileResult? = null
        override suspend fun cleanupUnavailablePending() = CleanupResult(0)
        override suspend fun restore(mediaKeys: List<MediaKey>): RestoreResult = forbidden()
        override suspend fun prepare(mediaKeys: List<MediaKey>): DeletionPlan = forbidden()
        override suspend fun markSystemPending(batchId: String): MarkPendingResult = forbidden()
        override suspend fun reconcile(batchId: String, approved: Boolean): ReconcileResult = forbidden()
        override suspend fun cancelPrepared(batchId: String): Unit = forbidden()
        override suspend fun stageSelection(mediaKeys: List<MediaKey>): StageResult = forbidden()
        override suspend fun reviewSelection(mediaKeys: List<MediaKey>): SelectionReview = forbidden()
        override suspend fun prepareSelection(mediaKeys: List<MediaKey>, expectedSourceRevisions: Map<MediaKey, String>): DeletionPlan = forbidden()
    }
}
