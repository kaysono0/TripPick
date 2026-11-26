package app.sweepphoto.ui.workspace

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.sweepphoto.data.workspace.WorkspaceGroup
import app.sweepphoto.data.workspace.WorkspaceGroupState
import app.sweepphoto.data.workspace.WorkspacePhoto
import app.sweepphoto.ui.theme.SweepPhotoTheme
import org.junit.Rule
import org.junit.Test

class ComparePageRestorationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun expandedPanelAndCurrentPhotoSurviveRecreation() {
        val restoration = showPage()
        compose.onNodeWithContentDescription("展开全部 3 张").performClick()
        compose.onNodeWithText("下滑收起").assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("下滑收起").assertIsDisplayed()
        compose.onNodeWithText("第 2 / 共 3 张", substring = true).assertIsDisplayed()
    }

    @Test
    fun dualModeAndChosenSecondPhotoSurviveRecreation() {
        val restoration = showPage()
        compose.onNodeWithContentDescription("对比照片").performClick()
        compose.onNodeWithContentDescription("第 1 张，共 3 张，未标记待删除").performClick()
        compose.onNodeWithText("A 第 2 张 · B 第 1 张", substring = true).assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithContentDescription("退出对比").assertIsDisplayed()
        compose.onNodeWithText("A 第 2 张 · B 第 1 张", substring = true).assertIsDisplayed()
    }

    private fun showPage(): StateRestorationTester {
        val photos = (1L..3L).map { id ->
            WorkspacePhoto("external", id, "content://restoration/photo/$id", "revision-$id", "2026-11-14")
        }
        val group = WorkspaceGroup(
            groupId = "restoration-group",
            day = "2026-11-14",
            photos = photos,
            recommendedMediaId = null,
            confidence = null,
            state = WorkspaceGroupState.PENDING
        )
        return StateRestorationTester(compose).also { restoration ->
            restoration.setContent {
                SweepPhotoTheme {
                    ComparePageScreen(group, photos[1].mediaKey, emptySet(), emptyMap(), {}, {})
                }
            }
        }
    }
}
