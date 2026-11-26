package app.sweepphoto.ui.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import app.sweepphoto.ui.theme.SweepPhotoTheme
import org.junit.Rule
import org.junit.Test

class AboutNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun documentsReturnToAboutAndUninstallCloses() {
        compose.setContent {
            SweepPhotoTheme { AboutScreen(onBack = {}) }
        }
        compose.onNodeWithText("隐私说明").performClick()
        compose.onNodeWithText("照片与相册").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("开源许可").performClick()
        compose.onNodeWithText("应用依赖").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("卸载与数据").performClick()
        compose.onNodeWithText("知道了").performClick()
        compose.onNodeWithText("隐私说明").assertIsDisplayed()
    }
}
