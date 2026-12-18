package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.core.ui.R as UiR
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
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
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ConnectorCardFooterTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun readyPhaseSendingFollowupRetainsSendingButtonAndKeyboardFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            var followup by mutableStateOf(FollowupState.Idle)
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorCardFooter(
                        id = "footer-ready-sending",
                        phase = ConnectorCardPhase.Ready,
                        followup = followup,
                        hasDetails = true,
                        applied = R.string.chat_connector_saved,
                        button = UiR.string.conversation_action_continue,
                        onClick = {},
                    )
                }
            }

            val continueButton = compose.onNode(hasText("Continue") and hasClickAction())
            continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue(it())
            }
            continueButton.assertIsFocused()

            compose.runOnIdle { followup = FollowupState.Sending }
            val sendingButton = compose.onNode(hasText("Sending…") and hasClickAction())
            sendingButton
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
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun applyingPhaseSwapsButtonLabelWithoutDuplicateStatusNote() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            var phase by mutableStateOf(ConnectorCardPhase.Ready)
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorCardFooter(
                        id = "footer-applying",
                        phase = phase,
                        followup = FollowupState.Idle,
                        hasDetails = true,
                        applied = R.string.chat_connector_saved,
                        button = R.string.chat_connector_allow,
                        appliesInline = true,
                        onClick = {},
                    )
                }
            }

            val allowButton = compose.onNode(hasText("Allow") and hasClickAction())
            allowButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            allowButton.assertIsFocused()

            compose.runOnIdle { phase = ConnectorCardPhase.Applying }
            compose
                .onNode(hasText("Saving request…") and hasClickAction())
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .assertIsFocused()
            assertEquals(
                1,
                compose.onAllNodesWithText("Saving request…").fetchSemanticsNodes().size,
            )
            compose.onNodeWithText("Allow").assertDoesNotExist()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun sheetBackedFooterKeepsReviewButtonIdleAndShowsStatusNoteWhileApplying() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            var phase by mutableStateOf(ConnectorCardPhase.Ready)
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorCardFooter(
                        id = "footer-review-applying",
                        phase = phase,
                        followup = FollowupState.Idle,
                        hasDetails = true,
                        applied = R.string.chat_connector_saved,
                        button = R.string.chat_connector_review,
                        onClick = {},
                    )
                }
            }

            compose.runOnIdle { phase = ConnectorCardPhase.Applying }
            compose.onNodeWithText("Saving request…").assertIsDisplayed()
            compose.onNode(hasText("Saving request…") and hasClickAction()).assertDoesNotExist()
            compose
                .onNode(hasText("Review") and hasClickAction())
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .assert(isNotFocusable())
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
