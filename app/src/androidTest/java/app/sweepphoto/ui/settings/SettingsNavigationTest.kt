package app.sweepphoto.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.sweepphoto.ui.theme.SweepPhotoTheme
import app.sweepphoto.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun crashSwitchShowsNextLaunchNote() {
        compose.setContent {
            var enabled by remember { mutableStateOf(true) }
            SweepPhotoTheme {
                SettingsScreen("完整访问", enabled, { enabled = it }, {}, {}, {})
            }
        }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).performClick()
        compose.onNodeWithText("关闭将在下次启动生效。").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertIsOff()
        compose.onNodeWithText("隐私说明").assertDoesNotExist()
        compose.onNodeWithText("给我们打分").assertDoesNotExist()
    }

    @Test
    fun themePickerUpdatesSelectedMode() {
        var latestMode = ThemeMode.WARM_MODERN
        compose.setContent {
            var mode by remember { mutableStateOf(ThemeMode.WARM_MODERN) }
            SweepPhotoTheme(themeMode = mode) {
                SettingsScreen(
                    photoAccessLabel = "完整访问",
                    crashUploadEnabled = true,
                    onToggleCrashUpload = {},
                    onOpenSystemSettings = {},
                    onExportDiagnostics = {},
                    onBack = {},
                    themeMode = mode,
                    onSelectThemeMode = {
                        mode = it
                        latestMode = it
                    }
                )
            }
        }
        compose.onNodeWithText("轻暖现代").assertIsDisplayed()
        compose.onNodeWithText("主题风格").performScrollTo().performClick()
        compose.onNodeWithText("选择主题风格").assertIsDisplayed()
        compose.onNodeWithText("跟随系统").assertIsDisplayed()
        compose.onNodeWithText("极简浅色").assertIsDisplayed()
        compose.onNodeWithText("深色暗室").assertIsDisplayed().performClick()

        compose.runOnIdle {
            assertEquals(ThemeMode.GALLERY_DARK, latestMode)
        }
        compose.onNodeWithText("深色暗室").assertIsDisplayed()
    }
}
