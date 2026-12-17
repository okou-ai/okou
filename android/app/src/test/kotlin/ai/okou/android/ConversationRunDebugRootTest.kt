package ai.okou.android

import ai.okou.android.auth.SessionModel
import android.content.Intent
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    internal val fixtureReady = CountDownLatch(1)

    override fun onCreate() {
        // MainActivity can warm history and read switches before the test method runs.
        transport.beforeResponse = { check(fixtureReady.await(10, TimeUnit.SECONDS)) }
        chatService = transport.service
        recoveryService = transport.service
        super.onCreate()
    }
}

@OptIn(ExperimentalTestApi::class)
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

    private val debugButtonMatcher = hasContentDescription("View run logs") and hasClickAction()
    private val copyButtonMatcher = hasContentDescription("Copy reply") and hasClickAction()

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }

    private fun promptEvent(id: String, seq: Long, text: String, run: String?) =
        historyEventWire(
            id,
            seq,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            run = run,
        )

    private fun replyEvent(id: String, seq: Long, content: String, run: String?) =
        historyEventWire(id, seq, payload = """{"content":${JsonPrimitive(content)}}""", run = run)

    private fun terminalEvent(id: String, seq: Long, type: String, run: String?) =
        historyEventWire(id, seq, type = type, payload = "null", run = run)

    private fun boundsByTag(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun assertDebugIntent(runId: String): Intent {
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals("https://debug.okou.ai/runs/$runId", intent.dataString)
        return intent
    }

    private fun assertBrowserUnavailableSnackbar(trigger: () -> Unit) {
        val shadowApp = shadowOf(app)
        compose.runOnIdle { shadowApp.checkActivities(true) }
        try {
            trigger()
            compose.waitUntilExactlyOneExists(hasText("Couldn’t open a browser."), 10_000)
        } finally {
            compose.runOnIdle { shadowApp.checkActivities(false) }
        }
    }

    private fun awaitAndClickText(text: String, scroll: Boolean = false) {
        compose.waitUntilExactlyOneExists(hasText(text), 10_000)
        val node = compose.onNodeWithText(text)
        if (scroll) node.performScrollTo().performClick() else node.performClick()
    }

    @Test
    fun debugSwitchDisabledHidesRunDebugLink() {
        app.settings.enabledFeatureSwitches = emptyList()
        openPersonalChat(hasText("Native history reply"))
        waitForDebugState(expected = false)

        compose.onNodeWithContentDescription("Copy reply").assertIsDisplayed()
        compose.onNodeWithContentDescription("View run logs").assertDoesNotExist()
    }

    @Test
    fun debugSwitchEnabledShowsLeftmostLinkOnCompletedSteeredTurnsAndOmitsWithoutRunId() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val steeredRunId = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(
                    "51385000-0000-4000-8000-000000000021",
                    1,
                    "First prompt",
                    steeredRunId,
                ),
                replyEvent(
                    "51385000-0000-4000-8000-000000000022",
                    2,
                    "First steered reply",
                    steeredRunId,
                ),
                promptEvent(
                    "51385000-0000-4000-8000-000000000023",
                    3,
                    "Follow-up steer",
                    steeredRunId,
                ),
                replyEvent(
                    "51385000-0000-4000-8000-000000000024",
                    4,
                    "Second steered reply",
                    steeredRunId,
                ),
                terminalEvent(
                    "51385000-0000-4000-8000-000000000025",
                    5,
                    "run.completed",
                    steeredRunId,
                ),
                replyEvent(
                    "51385000-0000-4000-8000-000000000026",
                    6,
                    "Legacy reply without run",
                    null,
                ),
            ),
        )

        openPersonalChat(hasText("Second steered reply"))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        val copyButtons = compose.onAllNodes(copyButtonMatcher)
        debugButtons.assertCountEquals(2)
        copyButtons.assertCountEquals(3)
        // Reverse LazyColumn places the newest (legacy, runId = null) row at index 0, so index 1
        // is the second steered turn carrying both View run logs and Copy reply on the same row.
        val steeredDebug = debugButtons[0].getUnclippedBoundsInRoot()
        val steeredCopy = copyButtons[1].getUnclippedBoundsInRoot()
        assertEquals(steeredDebug.top.value, steeredCopy.top.value, 1f)
        assertEquals(32f, (steeredCopy.left - steeredDebug.left).value, 1f)

        debugButtons[0].performClick()
        val intent = assertDebugIntent(steeredRunId)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)
    }

    @Test
    fun debugSwitchEnabledShowsLinkOnTextlessFailedAndStoppedTurnsWithProperClearance() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val failedRunId = "11111111-1111-4111-8111-111111111111"
        val stoppedRunId = "22222222-2222-4222-8222-222222222222"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(
                    "51385000-0000-4000-8000-000000000031",
                    1,
                    "Fail this run",
                    failedRunId,
                ),
                terminalEvent(
                    "51385000-0000-4000-8000-000000000032",
                    2,
                    "run.failed",
                    failedRunId,
                ),
                promptEvent(
                    "51385000-0000-4000-8000-000000000033",
                    3,
                    "Stop this run",
                    stoppedRunId,
                ),
                terminalEvent(HISTORY_LAST_EVENT, 4, "run.cancelled", stoppedRunId),
            ),
        )

        openPersonalChat(hasText(app.getString(R.string.history_cancelled)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        debugButtons.assertCountEquals(2)
        val stopped = boundsByTag("conversation_stopped")
        // Reverse LazyColumn places the latest (stopped) turn's reply actions at index 0 and the
        // earlier failed turn's reply actions at index 1.
        val stoppedActions =
            compose
                .onAllNodes(hasTestTag("conversation_reply_actions"))[0]
                .getUnclippedBoundsInRoot()
        assertEquals(24.dp, stopped.bottom - stopped.top)
        assertEquals(4.dp, stoppedActions.top - stopped.bottom)

        debugButtons[0].performClick()
        assertDebugIntent(stoppedRunId)
        debugButtons[1].performClick()
        assertDebugIntent(failedRunId)
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkDuringInProgressReplyingTurn() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val liveRunId = "33333333-3333-4333-8333-333333333333"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(
                    "51385000-0000-4000-8000-000000000041",
                    1,
                    "Stream a response",
                    liveRunId,
                ),
                replyEvent(
                    "51385000-0000-4000-8000-000000000042",
                    2,
                    "Partial streamed reply",
                    liveRunId,
                ),
            ),
        )

        openPersonalChat(hasText("Partial streamed reply"))
        waitForDebugState(expected = true)

        val debugButton = compose.onNode(debugButtonMatcher)
        val copyButton = compose.onNode(copyButtonMatcher)
        debugButton.assertIsDisplayed()
        copyButton.assertIsDisplayed()
        compose.onNodeWithContentDescription("Share reply").assertDoesNotExist()
        val actions = boundsByTag("conversation_reply_actions")
        val activity =
            compose
                .onNodeWithText(app.getString(R.string.conversation_replying))
                .getUnclippedBoundsInRoot()
        assertEquals(16f, (activity.top - actions.bottom).value, 1f)
        assertEquals(
            32f,
            (copyButton.getUnclippedBoundsInRoot().left -
                    debugButton.getUnclippedBoundsInRoot().left)
                .value,
            1f,
        )

        debugButton.performClick()
        assertDebugIntent(liveRunId)
    }

    @Test
    fun browserUnavailableShowsConversationSnackbar() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        openPersonalChat(hasText("Native history reply"))
        waitForDebugState(expected = true)

        assertBrowserUnavailableSnackbar {
            compose.onNode(debugButtonMatcher).performClick()
        }
        compose.onNodeWithText("Couldn’t open a browser.").assertIsDisplayed()
    }

    @Test
    fun shareSelectionHidesRunDebugLinkAndDisablingDebugInSettingsRemovesItImmediately() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        openPersonalChat(hasText("Native history reply"))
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
        awaitAndClickText("Developer options", scroll = true)
        awaitAndClickText("Feature switches", scroll = true)
        awaitAndClickText("_debug", scroll = true)
        awaitAndClickText("Turn off")
        compose.waitUntil("Disabling _debug settles", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            settingsModel().uiState.value.conversationOptions.value?.debug == false
        }
        compose.waitUntilExactlyOneExists(hasText("Default model"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        openPersonalChat(hasText("Native history reply"))
        compose.onAllNodesWithContentDescription("View run logs").assertCountEquals(0)
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkDuringProcessingAndTransitionsWithoutDuplicates() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val liveRunId = "44444444-4444-4444-8444-444444444444"
        val longPrompt = (1..24).joinToString("\\n") { "Processing prompt line $it" }
        val prompt = promptEvent("51385000-0000-4000-8000-000000000051", 1, longPrompt, liveRunId)
        app.transport.setHistoryEvents(CHAT_PERSONAL, listOf(prompt))

        openPersonalChat(hasText(app.getString(R.string.conversation_processing)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        debugButtons.assertCountEquals(1)
        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        val viewport = boundsByTag("conversation")
        val header = boundsByTag("conversation_reply_header")
        val actions = boundsByTag("conversation_reply_actions")
        val processing =
            compose
                .onNodeWithText(app.getString(R.string.conversation_processing))
                .getUnclippedBoundsInRoot()
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (processing.top - actions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - processing.bottom).value, 1f)

        assertBrowserUnavailableSnackbar { debugButtons[0].performClick() }

        // First streamed reply arrives: action ownership moves from activity row to reply with zero
        // duplicate action bars and keeps actions above the live activity row.
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                prompt,
                replyEvent(
                    "51385000-0000-4000-8000-000000000052",
                    2,
                    "First streamed reply",
                    liveRunId,
                ),
            ),
        )
        compose.runOnIdle { historyModel().refresh() }
        compose.waitUntilExactlyOneExists(hasText("First streamed reply"), 10_000)

        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(1)
        debugButtons.assertCountEquals(1)
        val copyButton = compose.onNode(copyButtonMatcher)
        copyButton.assertIsDisplayed()
        val replyActions = boundsByTag("conversation_reply_actions")
        val replying =
            compose
                .onNodeWithText(app.getString(R.string.conversation_replying))
                .getUnclippedBoundsInRoot()
        assertEquals(16f, (replying.top - replyActions.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - replying.bottom).value, 1f)
        assertEquals(
            32f,
            (copyButton.getUnclippedBoundsInRoot().left -
                    debugButtons[0].getUnclippedBoundsInRoot().left)
                .value,
            1f,
        )
    }

    @Test
    fun debugSwitchDisabledHidesActionBarDuringProcessingTurn() {
        app.settings.enabledFeatureSwitches = emptyList()
        val liveRunId = "55555555-5555-4555-8555-555555555555"
        val longPrompt = (1..24).joinToString("\\n") { "Working quietly line $it" }
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(promptEvent("51385000-0000-4000-8000-000000000061", 1, longPrompt, liveRunId)),
        )

        openPersonalChat(hasText(app.getString(R.string.conversation_processing)))
        waitForDebugState(expected = false)

        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        compose.onNodeWithContentDescription("View run logs").assertDoesNotExist()
        val viewport = boundsByTag("conversation")
        val header = boundsByTag("conversation_reply_header")
        val processing =
            compose
                .onNodeWithText(app.getString(R.string.conversation_processing))
                .getUnclippedBoundsInRoot()
        assertEquals(20f, (processing.top - header.bottom).value, 1f)
        assertEquals(19f, (viewport.bottom - processing.bottom).value, 1f)
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkOnTextlessCompletedTurn() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val completedRunId = "66666666-6666-4666-8666-666666666666"
        val promptId = "51385000-0000-4000-8000-000000000071"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(promptId, 1, "Run silent tool", completedRunId),
                terminalEvent(HISTORY_LAST_EVENT, 2, "run.completed", completedRunId),
            ),
        )

        openPersonalChat(hasText("Run silent tool"))
        waitForDebugState(expected = true)

        val prompt = boundsByTag("message_$promptId")
        val header = boundsByTag("conversation_reply_header")
        val actions = boundsByTag("conversation_reply_actions")
        val finishMark = boundsByTag("conversation_finish_mark")
        val debugButton = compose.onNode(debugButtonMatcher)
        debugButton.assertIsDisplayed()
        assertEquals(20f, (header.top - prompt.bottom).value, 1f)
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)

        debugButton.performClick()
        assertDebugIntent(completedRunId)
    }

    @Test
    fun debugSwitchEnabledShowsOkouHeaderOnMidHistoryEmptyRunAndOmitsSameRunSteerActions() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val earlierRunId = "88888888-8888-4888-8888-888888888888"
        val liveRunId = "99999999-9999-4999-8999-999999999999"
        val silentPromptId = "51385000-0000-4000-8000-000000000081"
        val firstSteerId = "51385000-0000-4000-8000-000000000083"
        val secondSteerId = "51385000-0000-4000-8000-000000000084"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(silentPromptId, 1, "Silent completed turn", earlierRunId),
                terminalEvent(
                    "51385000-0000-4000-8000-000000000082",
                    2,
                    "run.completed",
                    earlierRunId,
                ),
                promptEvent(firstSteerId, 3, "First steered prompt", liveRunId),
                promptEvent(secondSteerId, 4, "Second steered prompt", liveRunId),
            ),
        )

        openPersonalChat(hasText(app.getString(R.string.conversation_processing)))
        waitForDebugState(expected = true)

        val debugButtons = compose.onAllNodes(debugButtonMatcher)
        val headers = compose.onAllNodes(hasTestTag("conversation_reply_header"))
        val actionBars = compose.onAllNodes(hasTestTag("conversation_reply_actions"))
        debugButtons.assertCountEquals(2)
        headers.assertCountEquals(2)
        actionBars.assertCountEquals(2)

        val silentPrompt = boundsByTag("message_$silentPromptId")
        val firstSteer = boundsByTag("message_$firstSteerId")
        val secondSteer = boundsByTag("message_$secondSteerId")
        // Reverse LazyColumn places the live run's header/actions at index 0 and the earlier
        // completed textless run's synthesized header/actions at index 1.
        val liveHeader = headers[0].getUnclippedBoundsInRoot()
        val liveActions = actionBars[0].getUnclippedBoundsInRoot()
        val earlierHeader = headers[1].getUnclippedBoundsInRoot()
        val earlierActions = actionBars[1].getUnclippedBoundsInRoot()
        val processing =
            compose
                .onNodeWithText(app.getString(R.string.conversation_processing))
                .getUnclippedBoundsInRoot()

        assertEquals(20f, (earlierHeader.top - silentPrompt.bottom).value, 1f)
        assertEquals(4f, (earlierActions.top - earlierHeader.bottom).value, 1f)
        assertTrue(earlierActions.bottom <= firstSteer.top)
        assertTrue(liveHeader.top >= secondSteer.bottom)
        assertEquals(4f, (liveActions.top - liveHeader.bottom).value, 1f)
        assertEquals(16f, (processing.top - liveActions.bottom).value, 1f)

        debugButtons[0].performClick()
        assertDebugIntent(liveRunId)
        debugButtons[1].performClick()
        assertDebugIntent(earlierRunId)
    }

    @Test
    fun debugSwitchEnabledShowsRunDebugLinkOnPromptlessCompletedTurn() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val promptlessRunId = "77777777-7777-4777-8777-777777777777"
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(terminalEvent(HISTORY_LAST_EVENT, 1, "run.completed", promptlessRunId)),
        )

        openPersonalChat(hasTestTag("conversation_finish_mark"))
        waitForDebugState(expected = true)

        val header = boundsByTag("conversation_reply_header")
        val actions = boundsByTag("conversation_reply_actions")
        val finishMark = boundsByTag("conversation_finish_mark")
        val debugButton = compose.onNode(debugButtonMatcher)
        debugButton.assertIsDisplayed()
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)

        debugButton.performClick()
        assertDebugIntent(promptlessRunId)
    }

    private fun openPersonalChat(expected: SemanticsMatcher) {
        app.fixtureReady.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntilExactlyOneExists(expected, 10_000)
    }

    private fun historyModel() = compose.runOnIdle {
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.chats,
            )
            .history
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
