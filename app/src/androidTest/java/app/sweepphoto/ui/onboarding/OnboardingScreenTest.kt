package app.sweepphoto.ui.onboarding

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.sweepphoto.ui.theme.SweepPhotoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class OnboardingScreenTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun walksThreePagesAndFinishes() {
        var finished = 0
        compose.setContent {
            SweepPhotoTheme { OnboardingScreen(onDone = { finished++ }) }
        }

        compose.onNodeWithText("四张日落", substring = true).assertIsDisplayed()
        compose.onNodeWithText("继续").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("照片不出手机", substring = true).assertIsDisplayed()
        compose.onNodeWithText("继续").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("功能免费", substring = true).assertIsDisplayed()
        compose.onNodeWithText("开始整理").performClick()
        compose.waitForIdle()

        assertEquals(1, finished)
    }

    @Test
    fun skipFinishesFromFirstPage() {
        var finished = 0
        compose.setContent {
            SweepPhotoTheme { OnboardingScreen(onDone = { finished++ }) }
        }

        compose.onNodeWithText("跳过").performClick()
        compose.waitForIdle()

        assertEquals(1, finished)
    }
}
