package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
class ConversationApprovalCardTest {
    @get:Rule val compose = createComposeRule()

    private fun setOkouContent(content: @Composable () -> Unit) = compose.setContent {
        OkouTheme(dark = false, content = content)
    }

    @Test
    fun aNarrowRequestKeepsItsFrameFromPreparationToFallbackAtLargeType() {
        var phase by mutableIntStateOf(0)
        setOkouContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalConversationCardModelsPending provides true,
            ) {
                Column(Modifier.width(320.dp)) {
                    when (phase) {
                        0 -> ConversationActionWithoutModel(Modifier.conversationRequestSize())
                        1 ->
                            ConversationRequestCard(
                                title = "Access " + "to a long description ".repeat(8),
                                detail = "Check these permissions ".repeat(10),
                                icon = UiR.drawable.okou_ic_description,
                                separateActions = true,
                                onOpen = {},
                            ) {
                                OkouActionButton("Allow", onClick = {})
                            }
                        2 ->
                            ConversationRequestCard(
                                title = "Email draft",
                                detail = "Sent",
                                modifier = Modifier.testTag("mail"),
                                icon = UiR.drawable.okou_ic_mail,
                            )
                        else -> ConversationRequestFallback { Text("Original link ".repeat(30)) }
                    }
                    Spacer(Modifier.size(8.dp).testTag("after"))
                }
            }
        }
        val next = compose.onNodeWithTag("after")
        val position = next.getUnclippedBoundsInRoot().top
        for (step in 1..3) {
            compose.runOnIdle { phase = step }
            assertEquals(position, next.getUnclippedBoundsInRoot().top)
            if (step == 2) {
                val frame = compose.onNodeWithTag("mail").getUnclippedBoundsInRoot()
                fun bounds(text: String) =
                    compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertEquals(
                    (bounds("Email draft").top - frame.top).value,
                    (frame.bottom - bounds("Sent").bottom).value,
                    1f,
                )
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theUnavailableReasonScrollsWithoutMovingTheNextMessage() {
        var preparing by mutableStateOf(true)
        setOkouContent {
            CompositionLocalProvider(LocalConversationCardModelsPending provides preparing) {
                Column {
                    ConversationActionWithoutModel(Modifier)
                    Spacer(Modifier.size(8.dp).testTag("after"))
                }
            }
        }
        val next = compose.onNodeWithTag("after")
        val before = next.getUnclippedBoundsInRoot().top
        compose.runOnIdle { preparing = false }
        compose.onNodeWithTag("conversation_unavailable_action_card").assertHasNoClickAction()
        val reason = "This action doesn’t belong to this chat or is no longer valid."
        compose.onNodeWithText(reason).assertExists()
        val scroller = compose.onNode(hasScrollAction(), useUnmergedTree = true)
        val range =
            scroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(range.maxValue() > 0f)
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(0f, range.maxValue()))
        }
        compose.runOnIdle { assertEquals(range.maxValue(), range.value(), 1f) }
        assertEquals(before, next.getUnclippedBoundsInRoot().top)
    }

    @Test
    fun theCardOnlySummarizesAndItsSheetHoldsTheDecision() {
        var answers = 0
        setOkouContent {
            ConversationApprovalCard(
                title = "Cloud Browser",
                icon = UiR.drawable.okou_ic_language,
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
        setOkouContent {
            ConversationApprovalCard(
                title = "Form",
                icon = UiR.drawable.okou_ic_description,
                status = "Checking request…",
                testTag = "request",
                enabled = enabled,
                onOpen = { opened++ },
            )
        }
        val card = compose.onNodeWithTag("request")
        card.performClick()
        assertEquals(0, opened)

        compose.runOnIdle { enabled = true }
        card.performClick()
        assertEquals(1, opened)
    }
}
