package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorCardFooterTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun button(label: String) = compose.onNode(hasText(label) and hasClickAction())

    private fun withKeyboardFooter(
        id: String,
        @StringRes button: Int,
        appliesInline: Boolean = false,
        block: (MutableState<ConnectorCardPhase>, MutableState<FollowupState>) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val phase = mutableStateOf(ConnectorCardPhase.Ready)
            val followup = mutableStateOf(FollowupState.Idle)
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorCardFooter(
                        id = id,
                        phase = phase.value,
                        followup = followup.value,
                        hasDetails = true,
                        applied = R.string.chat_connector_saved,
                        button = button,
                        appliesInline = appliesInline,
                        onClick = {},
                    )
                }
            }
            block(phase, followup)
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun readyPhaseSendingFollowupRetainsSendingButtonAndKeyboardFocus() =
        withKeyboardFooter("footer-ready-sending", UiR.string.conversation_action_continue) {
            _,
            followup ->
            val continueButton = button("Continue")
            continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue(it())
            }
            continueButton.assertIsFocused()

            compose.runOnIdle { followup.value = FollowupState.Sending }
            button("Sending…")
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .assertIsFocused()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            assertEquals(1, compose.onAllNodesWithText("Sending…").fetchSemanticsNodes().size)
        }

    @Test
    fun failedFollowupKeepsContinueDisabledUntilPermissionCheckSucceeds() =
        withKeyboardFooter("footer-recheck", R.string.chat_connector_review) { phase, followup ->
            compose.runOnIdle {
                phase.value = ConnectorCardPhase.Reading
                followup.value = FollowupState.Failed
            }
            button("Continue").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("Checking request…").assertIsDisplayed()

            compose.runOnIdle { phase.value = ConnectorCardPhase.ReadFailed }
            button("Continue").assertIsNotEnabled()
            compose.onNodeWithText("Couldn’t check this request.").assertIsDisplayed()

            compose.runOnIdle { phase.value = ConnectorCardPhase.Applied }
            button("Continue").assertIsEnabled()
            compose.onNodeWithText("Couldn’t send the follow-up.").assertIsDisplayed()
        }

    @Test
    fun applyingPhaseSwapsButtonLabelWithoutDuplicateStatusNote() =
        withKeyboardFooter(
            "footer-applying",
            UiR.string.access_allow,
            appliesInline = true,
        ) { phase, _ ->
            val allowButton = button("Allow")
            allowButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            allowButton.assertIsFocused()

            compose.runOnIdle { phase.value = ConnectorCardPhase.Applying }
            button("Saving request…").assertIsDisplayed().assertIsNotEnabled().assertIsFocused()
            assertEquals(
                1,
                compose.onAllNodesWithText("Saving request…").fetchSemanticsNodes().size,
            )
            compose.onNodeWithText("Allow").assertDoesNotExist()
        }

    @Test
    fun sheetBackedFooterKeepsReviewButtonIdleAndShowsStatusNoteWhileApplying() =
        withKeyboardFooter("footer-review-applying", R.string.chat_connector_review) { phase, _ ->
            compose.runOnIdle { phase.value = ConnectorCardPhase.Applying }
            compose.onNodeWithText("Saving request…").assertIsDisplayed()
            button("Saving request…").assertDoesNotExist()
            button("Review").assertIsDisplayed().assertIsNotEnabled().assert(isNotFocusable())
        }
}
