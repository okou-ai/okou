package ai.okou.android

import ai.okou.android.auth.SessionModel
import android.content.Intent
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ConversationRunDebugApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val settings = SettingsApiFixture(transport)

    override fun onCreate() {
        chatService = transport.service
        recoveryService = transport.service
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ConversationRunDebugApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationRunDebugRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app
        get() = compose.activity.application as ConversationRunDebugApplication

    @After
    fun closeTransport() {
        val application = app
        compose.activityRule.scenario.close()
        application.transport.close()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun debugSwitchDisabledHidesRunDebugLink() {
        app.settings.enabledFeatureSwitches = emptyList()
        openPersonalChat(expectedText = "Native history reply")
        waitForDebugState(expected = false)

        compose.onNodeWithContentDescription("Copy reply").assertIsDisplayed()
        compose.onNodeWithContentDescription("Fork from here").assertDoesNotExist()
        compose.onNodeWithContentDescription("View run logs").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun debugSwitchEnabledShowsLeftmostLinkOnCompletedSteeredTurnsAndOmitsWithoutRunId() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val steeredRunId = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "51385000-0000-4000-8000-000000000021",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"First prompt"}]}}""",
                    run = steeredRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000022",
                    2,
                    payload = """{"content":${JsonPrimitive("First steered reply")}}""",
                    run = steeredRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000023",
                    3,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Follow-up steer"}]}}""",
                    run = steeredRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000024",
                    4,
                    payload = """{"content":${JsonPrimitive("Second steered reply")}}""",
                    run = steeredRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000025",
                    5,
                    type = "run.completed",
                    payload = "null",
                    run = steeredRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000026",
                    6,
                    payload = """{"content":${JsonPrimitive("Legacy reply without run")}}""",
                    run = null,
                ),
            ),
        )

        openPersonalChat(expectedText = "Second steered reply")
        waitForDebugState(expected = true)

        val debugButtons =
            compose.onAllNodes(hasContentDescription("View run logs") and hasClickAction())
        val copyButtons =
            compose.onAllNodes(hasContentDescription("Copy reply") and hasClickAction())
        debugButtons.assertCountEquals(2)
        copyButtons.assertCountEquals(3)
        // Reverse LazyColumn places the newest (legacy, runId = null) row at index 0, so index 1
        // is the second steered turn carrying both View run logs and Copy reply on the same row.
        val steeredDebug = debugButtons[0].getUnclippedBoundsInRoot()
        val steeredCopy = copyButtons[1].getUnclippedBoundsInRoot()
        assertEquals(steeredDebug.top.value, steeredCopy.top.value, 1f)
        assertEquals(32f, (steeredCopy.left - steeredDebug.left).value, 1f)

        debugButtons[0].performClick()
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://debug.okou.ai/runs/$steeredRunId", intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun debugSwitchEnabledShowsLinkOnTextlessFailedAndStoppedTurnsWithProperClearance() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val failedRunId = "11111111-1111-4111-8111-111111111111"
        val stoppedRunId = "22222222-2222-4222-8222-222222222222"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "51385000-0000-4000-8000-000000000031",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Fail this run"}]}}""",
                    run = failedRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000032",
                    2,
                    type = "run.failed",
                    payload = "null",
                    run = failedRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000033",
                    3,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Stop this run"}]}}""",
                    run = stoppedRunId,
                ),
                historyEventWire(
                    HISTORY_LAST_EVENT,
                    4,
                    type = "run.cancelled",
                    payload = "null",
                    run = stoppedRunId,
                ),
            ),
        )

        openPersonalChat(expectedText = app.getString(R.string.history_cancelled))
        waitForDebugState(expected = true)

        val debugButtons =
            compose.onAllNodes(hasContentDescription("View run logs") and hasClickAction())
        debugButtons.assertCountEquals(2)
        val stopped = compose.onNodeWithTag("conversation_stopped").getUnclippedBoundsInRoot()
        // Reverse LazyColumn places the latest (stopped) turn's reply actions at index 0 and the
        // earlier failed turn's reply actions at index 1.
        val stoppedActions =
            compose
                .onAllNodes(hasTestTag("conversation_reply_actions"))[0]
                .getUnclippedBoundsInRoot()
        assertEquals(24.dp, stopped.bottom - stopped.top)
        assertEquals(4.dp, stoppedActions.top - stopped.bottom)

        debugButtons[0].performClick()
        val stoppedIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals("https://debug.okou.ai/runs/$stoppedRunId", stoppedIntent.dataString)

        debugButtons[1].performClick()
        val failedIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals("https://debug.okou.ai/runs/$failedRunId", failedIntent.dataString)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun debugSwitchEnabledShowsRunDebugLinkDuringInProgressReplyingTurn() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val liveRunId = "33333333-3333-4333-8333-333333333333"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "51385000-0000-4000-8000-000000000041",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Stream a response"}]}}""",
                    run = liveRunId,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000042",
                    2,
                    payload = """{"content":${JsonPrimitive("Partial streamed reply")}}""",
                    run = liveRunId,
                ),
            ),
        )

        openPersonalChat(expectedText = "Partial streamed reply")
        waitForDebugState(expected = true)

        val debugButton =
            compose.onNode(hasContentDescription("View run logs") and hasClickAction())
        val copyButton = compose.onNode(hasContentDescription("Copy reply") and hasClickAction())
        debugButton.assertIsDisplayed()
        copyButton.assertIsDisplayed()
        compose.onNodeWithContentDescription("Share reply").assertDoesNotExist()
        assertEquals(
            32f,
            (copyButton.getUnclippedBoundsInRoot().left -
                    debugButton.getUnclippedBoundsInRoot().left)
                .value,
            1f,
        )

        debugButton.performClick()
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals("https://debug.okou.ai/runs/$liveRunId", intent.dataString)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun browserUnavailableShowsConversationSnackbar() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        openPersonalChat(expectedText = "Native history reply")
        waitForDebugState(expected = true)

        val shadowApp = shadowOf(app)
        compose.runOnIdle { shadowApp.checkActivities(true) }
        try {
            compose
                .onNode(hasContentDescription("View run logs") and hasClickAction())
                .performClick()
            compose.waitUntilExactlyOneExists(hasText("Couldn’t open a browser."), 10_000)
            compose.onNodeWithText("Couldn’t open a browser.").assertIsDisplayed()
        } finally {
            compose.runOnIdle { shadowApp.checkActivities(false) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun shareSelectionHidesRunDebugLinkAndDisablingDebugInSettingsRemovesItImmediately() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        openPersonalChat(expectedText = "Native history reply")
        waitForDebugState(expected = true)
        compose.onNodeWithContentDescription("View run logs").assertIsDisplayed()

        // Share conversation selection hides the reply action bar including View run logs.
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Share conversation").performClick()
        compose.waitUntilExactlyOneExists(hasText("Select all"), 10_000)
        compose.onNodeWithContentDescription("View run logs").assertDoesNotExist()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("View run logs"), 10_000)

        // Turning off _debug in Developer options -> Feature switches updates the conversation.
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText("Developer options"), 10_000)
        compose.onNodeWithText("Developer options").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Feature switches"), 10_000)
        compose.onNodeWithText("Feature switches").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("_debug"), 10_000)
        compose.onNodeWithText("_debug").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Turn off"), 10_000)
        compose.onNodeWithText("Turn off").performClick()
        compose.waitUntil("Disabling _debug settles", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            settingsModel().uiState.value.conversationOptions.value?.debug == false
        }
        compose.waitUntilExactlyOneExists(hasText("Default model"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntilExactlyOneExists(hasText("Native history reply"), 10_000)
        compose.onAllNodesWithContentDescription("View run logs").assertCountEquals(0)
    }

    @OptIn(ExperimentalTestApi::class)
    private fun openPersonalChat(expectedText: String) {
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntilExactlyOneExists(hasText(expectedText), 10_000)
    }

    private fun settingsModel() = compose.runOnIdle {
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
            .settings
    }

    private fun waitForDebugState(expected: Boolean) {
        val model = settingsModel()
        compose.waitUntil("Debug feature switch settles to $expected", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            app.settings.featureSwitchReads.get() > 0 &&
                model.uiState.value.conversationOptions.value?.debug == expected
        }
        compose.waitForIdle()
    }
}
