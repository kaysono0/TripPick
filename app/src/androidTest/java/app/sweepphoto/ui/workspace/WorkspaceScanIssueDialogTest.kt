package app.sweepphoto.ui.workspace

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.sweepphoto.ui.theme.SweepPhotoTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WorkspaceScanIssueDialogTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun showsFailureCopyAndBothActions() {
        var retried = false
        var later = false
        compose.setContent {
            SweepPhotoTheme {
                ScanIssueDialog(
                    title = "整理失败",
                    body = "没有可分析的照片，请检查权限后重试。",
                    onRetry = { retried = true },
                    onLater = { later = true }
                )
            }
        }
        compose.onNodeWithText("整理失败").assertIsDisplayed()
        compose.onNodeWithText("重试").assertIsDisplayed().performClick()
        compose.onNodeWithText("稍后").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertTrue(retried)
        assertTrue(later)
    }
}
