package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
    application = TestOkouApplication::class,
)
class BrowserInputDateTimeDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun timePickerUsesOkouConfirmationDialogWithSecureFlagAndEmitsCanonicalTime() {
        val picked = mutableListOf<String>()
        compose.setContent {
            OkouTheme(dark = false) {
                ConversationDateTimeActions(
                    date = null,
                    time = "09:30",
                    enabled = true,
                    secure = true,
                    clear = null,
                    pickDate = {},
                    pickTime = { picked += it },
                )
            }
        }

        compose.onNodeWithText("Choose time").performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        assertTrue(compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty())
        compose.runOnIdle {
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            assertTrue(
                checkNotNull(dialog.window).attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE != 0,
            )
        }
        compose.onNodeWithText("Cancel").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Select").assertHeightIsAtLeast(48.dp).performClick()

        compose.runOnIdle { assertEquals(listOf("09:30"), picked) }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun timePickerCancelClosesWithoutEmittingTime() {
        val picked = mutableListOf<String>()
        compose.setContent {
            OkouTheme(dark = false) {
                ConversationDateTimeActions(
                    date = null,
                    time = "14:45",
                    enabled = true,
                    secure = false,
                    clear = null,
                    pickDate = {},
                    pickTime = { picked += it },
                )
            }
        }

        compose.onNodeWithText("Choose time").performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()

        compose.runOnIdle { assertTrue(picked.isEmpty()) }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h480dp-mdpi")
    fun narrowWindowTimePickerFallsBackToTimeInputAndConfirms() {
        val picked = mutableListOf<String>()
        compose.setContent {
            OkouTheme(dark = false) {
                ConversationDateTimeActions(
                    date = null,
                    time = "08:15",
                    enabled = true,
                    secure = false,
                    clear = null,
                    pickDate = {},
                    pickTime = { picked += it },
                )
            }
        }

        compose.onNodeWithText("Choose time").performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        assertTrue(compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithText("Select").performScrollTo().assertIsDisplayed().performClick()

        compose.runOnIdle { assertEquals(listOf("08:15"), picked) }
        compose.onNode(isDialog()).assertDoesNotExist()
    }
}
