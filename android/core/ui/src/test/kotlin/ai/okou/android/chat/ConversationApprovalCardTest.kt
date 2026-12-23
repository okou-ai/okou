package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
class ConversationApprovalCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theCardOnlySummarizesAndItsSheetHoldsTheDecision() {
        var answers = 0
        compose.setContent {
            OkouTheme(dark = false) {
                ConversationApprovalCard(
                    title = "Cloud Browser",
                    icon = R.drawable.okou_ic_language,
                    status = "Review",
                    subtitle = "Check the booking page",
                    testTag = "request",
                ) { close ->
                    ConversationApprovalSheet(
                        "Cloud Browser",
                        onDismiss = close,
                        footer = { ConversationApprovalDone { answers++ } },
                    ) {
                        ConversationApprovalText("Check the booking page before paying")
                    }
                }
            }
        }
        val sheet = compose.onNodeWithTag(ConversationApprovalSheetTag)
        val card = compose.onNodeWithTag("request").assertHasClickAction()
        card.assert(hasText("Review · Check the booking page"))
        compose.onNodeWithText("Done").assertDoesNotExist()

        card.performClick()
        sheet.assertExists()
        compose.onNodeWithText("Check the booking page before paying").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitForIdle()
        sheet.assertDoesNotExist()
        assertEquals(0, answers)

        card.performClick()
        compose.onNodeWithText("Done").performClick()
        assertEquals(1, answers)
    }

    @Test
    fun aRequestThatCannotOpenIsNotATarget() {
        var enabled by mutableStateOf(false)
        var opened = 0
        compose.setContent {
            OkouTheme(dark = false) {
                ConversationApprovalCard(
                    title = "Form",
                    icon = R.drawable.okou_ic_description,
                    status = "Checking request…",
                    testTag = "request",
                    enabled = enabled,
                    onOpen = { opened++ },
                )
            }
        }
        val card = compose.onNodeWithTag("request")
        card.performClick()
        assertEquals(0, opened)

        compose.runOnIdle { enabled = true }
        card.performClick()
        assertEquals(1, opened)
    }
}
