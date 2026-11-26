package app.sweepphoto.ui.pending

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.deletion.PendingDeletionItem
import app.sweepphoto.ui.theme.SweepPhotoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PendingTileTest {
    @get:Rule val compose = createComposeRule()

    @Test fun photoBodyAndSelectionHaveIndependentActions() {
        var opens = 0
        var toggles = 0
        var selected = true
        val item = PendingDeletionItem("external", 1, "content://test/1", "", 1, "", FormatSafety.STATIC_VERIFIED)
        compose.setContent {
            var checked by remember { mutableStateOf(true) }
            SweepPhotoTheme {
                PendingTile(item, 1, 1, checked, onOpen = { opens++ }, onToggle = {
                    checked = !checked
                    selected = checked
                    toggles++
                })
            }
        }
        compose.onNodeWithTag("pending_photo_body_1").performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            assertEquals(0, toggles)
            assertTrue(selected)
        }
        compose.onNodeWithTag("pending_photo_selection_1").performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            assertEquals(1, toggles)
            assertEquals(false, selected)
        }
    }
}
